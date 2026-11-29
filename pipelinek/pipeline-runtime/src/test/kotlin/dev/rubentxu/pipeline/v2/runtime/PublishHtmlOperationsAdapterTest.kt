package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.HtmlReportPublished
import dev.rubentxu.pipeline.v2.events.NullEventSink
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentResult
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The naming border of the publish adapter.
 *
 * The guarantee: a run identity that cannot name the reports root is refused,
 * with the reason stated, and leaves no durable location behind — while a run
 * identity that can name it publishes as it always did.
 *
 * The reports root is named after the run, so a name that cannot carry the run
 * would put two runs in one directory: on a volume that folds case — APFS by
 * default, exFAT — the same identity in upper case and in lower case are one
 * directory, and the reader
 * of one would be handed the reports of the other. The identity is refused at
 * the border instead, because a durable name that is not the identity is a
 * folded name.
 *
 * The remaining rows state what a publication guarantees once it is accepted: the
 * original bytes and relative paths are captured and read back by capture identity
 * after the workspace changes or disappears, no page is generated over the author's
 * files, two publications under one name never share an identity, absence is
 * `SKIPPED` only when the directory is truly missing, and symbolic links and runaway
 * reports are refused before anything is stored.
 */
class PublishHtmlOperationsAdapterTest {

    @TempDir
    lateinit var tempDir: Path

    private fun adapter(workspace: Path, controlRoot: Path, runId: String = "run-1") =
        PublishHtmlOperationsAdapter(
            runIdString = runId,
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = NullEventSink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )

    @Test
    fun `refuses a publish whose run identity cannot name the reports root`() {
        val workspace = tempDir.resolve("ws")
        Files.createDirectories(workspace.resolve("reports"))
        Files.writeString(workspace.resolve("reports/page.html"), "<html></html>")
        val controlRoot = tempDir.resolve("control")
        Files.createDirectories(controlRoot)

        val published = adapter(workspace, controlRoot, runId = "RUN-1")
            .publish(PublishHtmlInput(name = "report", reportDir = "reports", reportFiles = "*.html"))

        val failure = assertInstanceOf(PublishHtmlFailed::class.java, published)
        assertEquals(FailureKind.USER, failure.failureKind)
        assertTrue(
            failure.message.contains("cannot name a durable location"),
            "the refusal must name the reason it refuses, was: ${failure.message}",
        )
        assertFalse(
            Files.exists(controlRoot.resolve("reports")),
            "a refused identity must not leave a durable location behind",
        )
    }

    private class RecordingSink : EventSink {
        val appended = mutableListOf<DomainEvent>()
        override fun append(event: DomainEvent) {
            appended.add(event)
        }
        override fun eventsFor(runId: String): Sequence<DomainEvent> = appended.asSequence()
    }

    private val workspace: Path get() = tempDir.resolve("ws")
    private val controlRoot: Path get() = tempDir.resolve("control")

    private fun publisher(sink: EventSink, limits: PublishHtmlLimits = PublishHtmlLimits()) =
        PublishHtmlOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
            limits = limits,
        )

    private fun writeReport(vararg files: Pair<String, ByteArray>) {
        Files.createDirectories(controlRoot)
        for ((rel, bytes) in files) {
            val target = workspace.resolve("report").resolve(rel)
            Files.createDirectories(target.parent)
            Files.write(target, bytes)
        }
    }

    private fun input(name: String = "site", allowMissing: Boolean = false) =
        PublishHtmlInput(name = name, reportDir = "report", reportFiles = "**", allowMissing = allowMissing)

    private fun readBack(captureId: String?): ByteArray {
        val content = RetainedCaptureStore(controlRoot).open(requireNotNull(captureId))
        return assertInstanceOf(CapturedContentResult.Content::class.java, content).bytes
    }

    private fun captureRoots(): List<Path> {
        val artefacts = controlRoot.resolve("artefacts")
        if (!Files.exists(artefacts)) return emptyList()
        return Files.walk(artefacts).use { it.filter { path -> Files.isRegularFile(path) }.toList() }
    }

    private val indexBytes = "<html><link href=\"style.css\"><img src=\"img/logo.png\"></html>".toByteArray()
    private val cssBytes = "body { color: #123456 }".toByteArray()
    private val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 1, 2, -1, -128)

    @Test
    fun `a published tree keeps its bytes and paths and is read back after the workspace is gone`() {
        writeReport("index.html" to indexBytes, "style.css" to cssBytes, "img/logo.png" to pngBytes)
        val sink = RecordingSink()

        val published = assertInstanceOf(PublishHtmlPublished::class.java, publisher(sink).publish(input()))

        assertEquals(listOf("img/logo.png", "index.html", "style.css"), published.entries.map { it.relPath })
        assertEquals(listOf("index.html"), published.entryPoints)
        // The original files change and then disappear: the receipt still names what was published.
        Files.writeString(workspace.resolve("report/index.html"), "changed after the publication")
        Files.delete(workspace.resolve("report/style.css"))
        workspace.toFile().deleteRecursively()

        val byPath = published.entries.associateBy { it.relPath }
        assertArrayEquals(indexBytes, readBack(byPath.getValue("index.html").captureId))
        assertArrayEquals(cssBytes, readBack(byPath.getValue("style.css").captureId))
        assertArrayEquals(pngBytes, readBack(byPath.getValue("img/logo.png").captureId))
        // No page is generated over the original: the visible copy is the author's file.
        assertArrayEquals(indexBytes, Files.readAllBytes(Path.of(published.targetPath, "index.html")))
        val event = sink.appended.filterIsInstance<HtmlReportPublished>().single()
        assertEquals(published.publicationId, event.publicationId)
        assertEquals("html-bundle/1", event.format)
        assertEquals(published.entries, event.entries)
    }

    @Test
    fun `a bundle without an index declares no entry point and receives no generated page`() {
        writeReport("page.html" to indexBytes)

        val published = assertInstanceOf(
            PublishHtmlPublished::class.java,
            publisher(RecordingSink()).publish(input()),
        )

        assertEquals(emptyList<String>(), published.entryPoints)
        assertEquals(listOf("page.html"), published.entries.map { it.relPath })
        assertFalse(Files.exists(Path.of(published.targetPath, "index.html")))
    }

    @Test
    fun `two publications under one name get distinct identities and each reads back its own bytes`() {
        writeReport("index.html" to "first".toByteArray())
        val first = assertInstanceOf(PublishHtmlPublished::class.java, publisher(RecordingSink()).publish(input()))
        Files.write(workspace.resolve("report/index.html"), "second".toByteArray())
        val second = assertInstanceOf(PublishHtmlPublished::class.java, publisher(RecordingSink()).publish(input()))

        assertNotEquals(first.publicationId, second.publicationId)
        assertNotEquals(first.entries.single().captureId, second.entries.single().captureId)
        assertArrayEquals("first".toByteArray(), readBack(first.entries.single().captureId))
        assertArrayEquals("second".toByteArray(), readBack(second.entries.single().captureId))
    }

    @Test
    fun `a missing report directory is skipped only when allowMissing says so`() {
        Files.createDirectories(workspace)
        Files.createDirectories(controlRoot)

        val skipped = publisher(RecordingSink()).publish(input(allowMissing = true))
        val refused = publisher(RecordingSink()).publish(input(allowMissing = false))

        assertEquals(PublishHtmlSkipped(PublishHtmlSkipReason.DIRECTORY_MISSING), skipped)
        assertEquals(FailureKind.SCRIPT, assertInstanceOf(PublishHtmlFailed::class.java, refused).failureKind)
    }

    @Test
    fun `an unreadable report directory fails even with allowMissing and is never reported as absent`() {
        writeReport("index.html" to indexBytes)
        val parent = workspace.resolve("locked")
        Files.createDirectories(parent.resolve("report"))
        Files.write(parent.resolve("report/index.html"), indexBytes)
        assertTrue(parent.toFile().setExecutable(false) && parent.toFile().setReadable(false))
        try {
            val result = publisher(RecordingSink()).publish(
                PublishHtmlInput(name = "locked", reportDir = "locked/report", reportFiles = "**", allowMissing = true),
            )

            val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
            assertEquals(FailureKind.INFRASTRUCTURE, failure.failureKind)
        } finally {
            parent.toFile().setReadable(true)
            parent.toFile().setExecutable(true)
        }
    }

    @Test
    fun `a symbolic link inside the report is refused and leaves no capture behind`() {
        writeReport("index.html" to indexBytes, "real.css" to cssBytes)
        Files.createSymbolicLink(workspace.resolve("report/alias.css"), workspace.resolve("report/real.css"))

        val result = publisher(RecordingSink()).publish(input())

        val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertTrue(failure.message.contains("symlink"), failure.message)
        assertEquals(emptyList<Path>(), captureRoots())
    }

    @Test
    fun `a report over the file count or byte limits is refused whole`() {
        writeReport("a.html" to indexBytes, "b.html" to indexBytes)

        val tooMany = publisher(RecordingSink(), PublishHtmlLimits(maxFiles = 1)).publish(input())
        val tooBigFile = publisher(RecordingSink(), PublishHtmlLimits(maxFileBytes = 4)).publish(input())
        val tooBigTotal = publisher(
            RecordingSink(),
            PublishHtmlLimits(maxTotalBytes = indexBytes.size.toLong() + 1),
        ).publish(input())

        assertTrue(assertInstanceOf(PublishHtmlFailed::class.java, tooMany).message.contains("files"))
        assertTrue(assertInstanceOf(PublishHtmlFailed::class.java, tooBigFile).message.contains("per file"))
        assertTrue(assertInstanceOf(PublishHtmlFailed::class.java, tooBigTotal).message.contains("in total"))
        assertEquals(emptyList<Path>(), captureRoots())
    }
}
