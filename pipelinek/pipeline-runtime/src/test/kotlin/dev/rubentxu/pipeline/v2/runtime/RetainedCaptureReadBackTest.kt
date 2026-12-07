package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentReadPort
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentRefusal
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentResult
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentStreamResult
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The public read-back of captured content, measured against the real archive adapter.
 *
 * A consumer that retained only the control root and a capture identity reads the content
 * the capture secured, whatever became of the workspace file afterwards. The fixture is a
 * real directory tree and the real adapter writes it, so a drift between what the archive
 * step records and what the reader resolves is observable here.
 */
class RetainedCaptureReadBackTest {

    @TempDir
    lateinit var tempDir: Path

    private val workspace: Path get() = tempDir.resolve("ws")
    private val controlRoot: Path get() = tempDir.resolve("control")

    private class NullSink : EventSink {
        override fun append(event: DomainEvent) = Unit
        override fun eventsFor(runId: String): Sequence<DomainEvent> = emptySequence()
    }

    private fun archive(visibleName: String): CaptureReceipt {
        Files.createDirectories(controlRoot)
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = NullSink(),
            executionLocation = ExecutionLocation(WorkspaceLease.Managed(workspace), workspace),
        )
        return assertInstanceOf(
            ArchiveArtifactsSuccess::class.java,
            adapter.archive(ArchiveArtifactsInput(artifacts = visibleName)),
        ).files.single()
    }

    private fun content(captureId: String): CapturedContentResult.Content =
        assertInstanceOf(CapturedContentResult.Content::class.java, RetainedCaptureStore(controlRoot).open(captureId))

    private fun refusal(captureId: String): CapturedContentRefusal =
        assertInstanceOf(
            CapturedContentResult.Refused::class.java,
            RetainedCaptureStore(controlRoot).open(captureId),
        ).refusal

    @Test
    fun `incremental capture validates the retained bytes and closes an abandoned read`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        val receipt = archive("build/**")
        Files.delete(workspace.resolve("build/a.txt"))
        val store = RetainedCaptureStore(controlRoot)
        val opened = assertInstanceOf(CapturedContentStreamResult.Content::class.java, store.openStream(receipt.captureId.value))
        assertEquals(receipt.size, opened.sizeBytes)
        assertEquals(receipt.blobId.value, opened.sha256)
        val buffer = ByteArray(3)
        val bytes = ByteArrayOutputStream()
        opened.stream.use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                bytes.write(buffer, 0, n)
            }
        }
        assertArrayEquals("captured-content".toByteArray(), bytes.toByteArray())
        val abandoned = assertInstanceOf(CapturedContentStreamResult.Content::class.java, store.openStream(receipt.captureId.value))
        abandoned.stream.read()
        abandoned.stream.close()
        assertThrows(IOException::class.java) { abandoned.stream.read() }
        assertArrayEquals(bytes.toByteArray(), content(receipt.captureId.value).bytes)
        Files.writeString(
            controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(receipt.blobId.value),
            "z".repeat(receipt.size.toInt()),
        )
        val corrupt = assertInstanceOf(CapturedContentStreamResult.Content::class.java, store.openStream(receipt.captureId.value))
        assertThrows(IOException::class.java) { corrupt.stream.use { it.readBytes() } }
        assertThrows(IOException::class.java) { corrupt.stream.read() }
        assertInstanceOf(CapturedContentRefusal.Diverged::class.java, refusal(receipt.captureId.value))
    }

    @Test
    fun `incremental capture refuses a link and opens captures above the array ceiling without buffering`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        val receipt = archive("build/**")
        val blobDir = controlRoot.resolve("artefacts/run-1/stage-a/_blobs")
        val blob = blobDir.resolve(receipt.blobId.value)
        Files.delete(blob)
        Files.createSymbolicLink(blob, workspace.resolve("build/a.txt").toAbsolutePath())
        val store = RetainedCaptureStore(controlRoot)
        val linkRefused = assertInstanceOf(
            CapturedContentStreamResult.Refused::class.java,
            store.openStream(receipt.captureId.value),
        )
        assertInstanceOf(CapturedContentRefusal.Unreadable::class.java, linkRefused.refusal)

        val largeSize = CapturedContentReadPort.MAX_READ_BACK_BYTES + 1L
        val largeSha = Sha256.ofText("placeholder-above-ceiling")
        val largeBlob = blobDir.resolve(largeSha)
        FileChannel.open(
            largeBlob,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
        ).use { channel ->
            channel.position(largeSize - 1L)
            channel.write(ByteBuffer.wrap(byteArrayOf(0x2a)))
        }
        store.record(blobDir, "large-capture-1", "run-1", "stage-a", "large.bin", largeSha, largeSize)

        assertInstanceOf(CapturedContentRefusal.Unreadable::class.java, refusal("large-capture-1"))
        val largeStream = assertInstanceOf(
            CapturedContentStreamResult.Content::class.java,
            store.openStream("large-capture-1"),
        )
        assertEquals(largeSize, largeStream.sizeBytes)
        largeStream.stream.use { stream ->
            val head = ByteArray(16)
            val n = stream.read(head)
            assertEquals(16, n)
        }
    }

    @Test
    fun `an archived file that was deleted from the workspace is read back with the captured content`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        val receipt = archive("build/**")
        Files.delete(workspace.resolve("build/a.txt"))

        val read = content(receipt.captureId.value)

        assertArrayEquals("captured-content".toByteArray(), read.bytes)
        assertEquals(Sha256.ofText("captured-content"), read.sha256)
        assertEquals("build/a.txt", read.name)
        assertEquals("run-1", read.runId)
        assertEquals("stage-a", read.stageName)
    }

    @Test
    fun `a replaced file reads back per capture, each identity with its own bytes`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "first-version")
        val first = archive("build/**")
        Files.writeString(workspace.resolve("build/a.txt"), "second-version")
        val second = archive("build/**")
        Files.writeString(workspace.resolve("build/a.txt"), "third-version")

        assertArrayEquals("first-version".toByteArray(), content(first.captureId.value).bytes)
        assertArrayEquals("second-version".toByteArray(), content(second.captureId.value).bytes)
    }

    @Test
    fun `an identity nothing recorded, or one that is not a path segment, is an unknown capture`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        archive("build/**")

        assertInstanceOf(CapturedContentRefusal.UnknownCapture::class.java, refusal("no-such-capture"))
        assertInstanceOf(CapturedContentRefusal.UnknownCapture::class.java, refusal("../../escape"))
        assertInstanceOf(CapturedContentRefusal.UnknownCapture::class.java, refusal(""))
    }

    @Test
    fun `a control root that holds no retention tree answers unknown capture, never a failure`() {
        Files.createDirectories(controlRoot)

        assertInstanceOf(CapturedContentRefusal.UnknownCapture::class.java, refusal("any-capture"))
    }

    @Test
    fun `retained bytes that digest to another identity are refused with both digests`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        val receipt = archive("build/**")
        val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(receipt.blobId.value)
        Files.writeString(blob, "z".repeat(receipt.size.toInt()))

        val diverged = assertInstanceOf(CapturedContentRefusal.Diverged::class.java, refusal(receipt.captureId.value))

        assertEquals(receipt.blobId.value, diverged.expectedSha256)
        assertEquals(Sha256.ofText("z".repeat(receipt.size.toInt())), diverged.actualSha256)
    }

    @Test
    fun `a link planted at the digest address is refused instead of followed`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        val receipt = archive("build/**")
        val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(receipt.blobId.value)
        Files.delete(blob)
        Files.createSymbolicLink(blob, workspace.resolve("build/a.txt").toAbsolutePath())

        assertInstanceOf(CapturedContentRefusal.Unreadable::class.java, refusal(receipt.captureId.value))
    }

    @Test
    fun `an address that lost its bytes is unreadable and says so`() {
        Files.createDirectories(workspace.resolve("build"))
        Files.writeString(workspace.resolve("build/a.txt"), "captured-content")
        val receipt = archive("build/**")
        Files.delete(controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(receipt.blobId.value))

        val unreadable = assertInstanceOf(CapturedContentRefusal.Unreadable::class.java, refusal(receipt.captureId.value))

        assertEquals(receipt.captureId.value, unreadable.captureId)
    }
}
