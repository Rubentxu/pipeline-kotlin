package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.events.NullEventSink
import dev.rubentxu.pipeline.v2.runtime.capture.BatchResult
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentResult
import dev.rubentxu.pipeline.v2.runtime.capture.PreparedCapture
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The staged capture at its own seam.
 *
 * The claim under trial: a staged batch through the real archive adapter
 * yields sorted receipts whose bytes read back, with the staging snapshot
 * removed; a commitment interrupted after preparation preserves the cause
 * untouched and still leaves no staging behind; a receipt over the
 * publication ceilings is a script refusal with the staging cleaned; and a
 * staging removal that fails on the receipt path becomes the failure, with
 * the retried removal suppressed after it instead of replacing it.
 */
class HtmlCaptureTest {

    @TempDir
    lateinit var tempDir: Path

    private val controlRoot: Path get() = tempDir.resolve("control")

    private fun adapter(
        zone: String = "html-site-publication",
        commit: ((RetainedCaptureStore, Path, List<PreparedCapture>) -> BatchResult)? = null,
    ): ArchiveArtifactsOperationsAdapter {
        val created = object : ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = zone, index = 0),
            controlDirRoot = controlRoot,
            eventSink = NullEventSink,
            workspaceBase = null,
        ) {
            override fun commitBatch(
                store: RetainedCaptureStore,
                blobDir: Path,
                staged: List<PreparedCapture>,
            ): BatchResult = commit?.invoke(store, blobDir, staged) ?: super.commitBatch(store, blobDir, staged)
        }
        return created
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun snapshot(vararg files: Pair<String, ByteArray>): Path {
        Files.createDirectories(controlRoot)
        val snapshot = Files.createTempDirectory(controlRoot, ".html-capture-")
        for ((rel, bytes) in files) {
            val target = snapshot.resolve(rel)
            Files.createDirectories(target.parent)
            Files.write(target, bytes)
        }
        return snapshot
    }

    private fun readBack(captureId: String?): ByteArray {
        val content = RetainedCaptureStore(controlRoot).open(requireNotNull(captureId))
        return assertInstanceOf(CapturedContentResult.Content::class.java, content).bytes
    }

    private val indexBytes = "<html>index</html>".toByteArray()
    private val cssBytes = "body { color: #123456 }".toByteArray()

    @Test
    fun `a staged batch is captured into sorted receipts and the staging snapshot is removed`() {
        val snapshot = snapshot("index.html" to indexBytes, "style.css" to cssBytes)
        val staged = listOf(snapshot.resolve("style.css"), snapshot.resolve("index.html"))

        val outcome = HtmlCapture.capture(
            adapter = adapter(),
            snapshot = snapshot,
            staged = staged,
            limits = PublishHtmlLimits(),
            cleanup = ::deleteTree,
        )

        val receipt = assertInstanceOf(HtmlCapture.Outcome.Receipt::class.java, outcome)
        assertEquals(listOf("index.html", "style.css"), receipt.entries.map { it.relPath })
        assertEquals(listOf("index.html"), receipt.entryPoints)
        assertEquals(emptyList<Path>(), receipt.pendingCleanup)
        assertFalse(Files.exists(snapshot), "the capture owns the snapshot and removes it on the receipt path")
        val byPath = receipt.entries.associateBy { it.relPath }
        assertArrayEquals(indexBytes, readBack(byPath.getValue("index.html").captureId))
        assertArrayEquals(cssBytes, readBack(byPath.getValue("style.css").captureId))
        assertEquals(indexBytes.size.toLong(), byPath.getValue("index.html").sizeBytes)
    }

    @Test
    fun `a commitment interrupted after preparation preserves the cause and cleans the staging`() {
        val snapshot = snapshot("index.html" to indexBytes)
        val interrupted = IOException("commit interrupted")
        var cleanupCalls = 0

        val outcome = HtmlCapture.capture(
            adapter = adapter(commit = { _, _, _ -> throw interrupted }),
            snapshot = snapshot,
            staged = listOf(snapshot.resolve("index.html")),
            limits = PublishHtmlLimits(),
            cleanup = { path ->
                cleanupCalls++
                deleteTree(path)
            },
        )

        val failure = assertInstanceOf(HtmlCapture.Outcome.Failure::class.java, outcome)
        assertSame(interrupted, failure.cause, "the interrupting cause is preserved untouched and first")
        assertEquals(FailureKind.INFRASTRUCTURE, failure.kind)
        assertEquals(1, cleanupCalls)
        assertFalse(Files.exists(snapshot), "a failed capture leaves no staging behind")
    }

    @Test
    fun `a captured receipt over the publication byte limit is a script refusal and cleans the staging`() {
        val snapshot = snapshot("index.html" to "12345".toByteArray())

        val outcome = HtmlCapture.capture(
            adapter = adapter(),
            snapshot = snapshot,
            staged = listOf(snapshot.resolve("index.html")),
            limits = PublishHtmlLimits(maxFileBytes = 2),
            cleanup = ::deleteTree,
        )

        val failure = assertInstanceOf(HtmlCapture.Outcome.Failure::class.java, outcome)
        assertEquals(FailureKind.SCRIPT, failure.kind)
        assertInstanceOf(ArchiveCaptureRefusal::class.java, failure.cause)
        assertTrue(
            failure.cause.message.orEmpty().contains("captured receipt exceeds the publication byte limit"),
            failure.cause.message,
        )
        assertFalse(Files.exists(snapshot), "a refused receipt leaves no staging behind")
    }

    @Test
    fun `a staging removal failure on the receipt path is the failure and the retry is suppressed after it`() {
        val snapshot = snapshot("index.html" to indexBytes)
        var calls = 0
        try {
            val outcome = HtmlCapture.capture(
                adapter = adapter(),
                snapshot = snapshot,
                staged = listOf(snapshot.resolve("index.html")),
                limits = PublishHtmlLimits(),
                cleanup = { path ->
                    calls++
                    throw AccessDeniedException(path.toString())
                },
            )

            val failure = assertInstanceOf(HtmlCapture.Outcome.Failure::class.java, outcome)
            assertEquals(FailureKind.INFRASTRUCTURE, failure.kind)
            val cause = assertInstanceOf(HtmlCleanupFailure::class.java, failure.cause)
            assertTrue(cause.message.orEmpty().contains("cleanup failed (AccessDeniedException)"), cause.message)
            assertEquals(1, cause.suppressed.size)
            val retried = assertInstanceOf(HtmlCleanupFailure::class.java, cause.suppressed.single())
            assertInstanceOf(AccessDeniedException::class.java, retried.cause)
            assertEquals(2, calls, "the receipt removal is retried once on the failure path before announcing")
            assertTrue(Files.exists(snapshot), "a removal that always fails leaves its residue named, not hidden")
        } finally {
            deleteTree(snapshot)
        }
    }
}
