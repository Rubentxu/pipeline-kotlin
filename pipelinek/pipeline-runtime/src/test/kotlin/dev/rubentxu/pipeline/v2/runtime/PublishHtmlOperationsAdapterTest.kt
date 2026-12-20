package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.HtmlReportPublished
import dev.rubentxu.pipeline.v2.events.NullEventSink
import dev.rubentxu.pipeline.v2.runtime.capture.BatchResult
import dev.rubentxu.pipeline.v2.runtime.capture.CapturedContentResult
import dev.rubentxu.pipeline.v2.runtime.capture.PreparedCapture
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
    fun `a committed capture with pending cleanup reaches the publication instead of being dropped`() {
        writeReport("index.html" to indexBytes)
        val pending = controlRoot.resolve(".backup-left-behind")
        val ops = object : PublishHtmlOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = RecordingSink(),
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        ) {
            override fun captureAdapter(zone: String): ArchiveArtifactsOperationsAdapter =
                object : ArchiveArtifactsOperationsAdapter(
                    runIdString = "run-1",
                    stageIdentity = StageIdentity(name = zone, index = 0),
                    controlDirRoot = controlRoot,
                    eventSink = NullEventSink,
                    executionLocation = ExecutionLocation(
                        workspace = WorkspaceLease.Managed(workspace),
                        cwd = workspace,
                    ),
                ) {
                    override fun commitBatch(
                        store: RetainedCaptureStore,
                        blobDir: Path,
                        staged: List<PreparedCapture>,
                    ): BatchResult {
                        val committed = assertInstanceOf(
                            BatchResult.Committed::class.java,
                            super.commitBatch(store, blobDir, staged),
                        )
                        return BatchResult.CommittedWithPendingCleanup(
                            committed.captureIds,
                            listOf(pending),
                            java.io.IOException("the store went away"),
                        )
                    }
                }
        }

        val published = assertInstanceOf(PublishHtmlPublished::class.java, ops.publish(input()))

        assertEquals(
            listOf(pending.toString()),
            published.pendingCleanup.map { it.toString() },
            "the declared residue travels with the publication instead of being dropped",
        )
        assertArrayEquals(
            indexBytes,
            readBack(published.entries.single().captureId),
            "the publication stays valid while leftovers are declared",
        )
    }

    @Test
    fun `publication is emitted only after snapshot cleanup and sink failure is not republished as refusal`() {
        writeReport("index.html" to indexBytes)
        val events = mutableListOf<DomainEvent>()
        val sink = object : EventSink {
            override fun append(event: DomainEvent) {
                events.add(event)
                if (event is HtmlReportPublished) {
                    Files.list(controlRoot).use { paths ->
                        assertTrue(paths.noneMatch { it.fileName.toString().startsWith(".html-capture-") })
                    }
                    throw java.io.IOException("sink failed after append")
                }
            }
            override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
        }
        org.junit.jupiter.api.assertThrows<java.io.IOException> { publisher(sink).publish(input()) }
        assertEquals(1, events.size)
        assertInstanceOf(HtmlReportPublished::class.java, events.single())
    }

    @Test
    fun `published schema describes refusal and skip semantics`() {
        val schema = kotlinx.serialization.json.Json.parseToJsonElement(CorePublishHtmlStep.definition.contract.inputCodec.schema())
        val properties = (schema as kotlinx.serialization.json.JsonObject).getValue("properties") as kotlinx.serialization.json.JsonObject
        fun description(name: String): String =
            ((properties.getValue(name) as kotlinx.serialization.json.JsonObject).getValue("description") as kotlinx.serialization.json.JsonPrimitive).content
        assertTrue(description("keepAll").contains("refused"))
        assertTrue(description("allowMissing").contains("skipped"))
        assertFalse(description("allowMissing").contains("published"))
    }

    @Test
    fun `access denial during selection is an infrastructure failure even when missing is allowed`() {
        writeReport("index.html" to indexBytes)
        val sink = RecordingSink()
        val result = publisher(sink).publishWithSelection(input(allowMissing = true)) { path ->
            throw java.nio.file.AccessDeniedException(path.resolve("private").toString())
        }
        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.INFRASTRUCTURE, failed.failureKind)
        assertTrue(failed.message.contains("private"))
        assertTrue(sink.appended.none { it is HtmlReportPublished || it is dev.rubentxu.pipeline.v2.events.HtmlReportSkipped })
    }

    @Test
    fun `capture refuses an ancestor replaced with an external symlink before source opening`() {
        writeReport("sub/index.html" to "workspace".toByteArray())
        val external = Files.createDirectory(tempDir.resolve("external"))
        Files.writeString(external.resolve("index.html"), "outside")
        val report = workspace.resolve("report")
        val source = report.resolve("sub/index.html")
        val sink = RecordingSink()
        val result = publisher(sink).capture(input(), report, listOf(source), openSource = { path ->
            Files.move(report.resolve("sub"), report.resolve("old-sub"))
            Files.createSymbolicLink(report.resolve("sub"), external)
            Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        })
        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(sink.appended.none { it is HtmlReportPublished })
        assertEquals(emptyList<Path>(), captureRoots())
        Files.list(controlRoot).use { paths ->
            assertTrue(paths.noneMatch { it.fileName.toString().startsWith(".html-capture-") })
        }
    }

    @Test
    fun `capture refuses an ancestor symlink through SecureDirectoryStream anchored opening`() {
        writeReport("index.html" to indexBytes)
        val external = Files.createDirectory(tempDir.resolve("external"))
        Files.writeString(external.resolve("secret.html"), "outside")
        val report = workspace.resolve("report")
        Files.createSymbolicLink(report.resolve("sub"), external)
        val source = report.resolve("sub/secret.html")
        val sink = RecordingSink()

        val result = publisher(sink).capture(input(), report, listOf(source))

        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(failed.message.contains("symlink"), failed.message)
        assertTrue(sink.appended.none { it is HtmlReportPublished })
        assertEquals(emptyList<Path>(), captureRoots())
        Files.list(controlRoot).use { paths ->
            assertTrue(paths.noneMatch { it.fileName.toString().startsWith(".html-capture-") })
        }
    }

    @Test
    fun `capture refuses an ancestor symlink in the portable non-SecureDirectoryStream fallback`() {
        writeReport("sub/index.html" to indexBytes)
        val external = Files.createDirectory(tempDir.resolve("external"))
        Files.writeString(external.resolve("index.html"), "outside")
        val report = workspace.resolve("report")
        Files.move(report.resolve("sub"), report.resolve("old-sub"))
        Files.createSymbolicLink(report.resolve("sub"), external)
        val source = report.resolve("sub/index.html")
        val sink = RecordingSink()

        val result = publisher(sink).capture(
            input(),
            report,
            listOf(source),
            allowSecureDirectoryStream = false,
        )

        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(failed.message.contains("symlink"), failed.message)
        assertTrue(sink.appended.none { it is HtmlReportPublished })
        assertEquals(emptyList<Path>(), captureRoots())
    }

    @Test
    fun `capture succeeds over nested directories via both SecureDirectoryStream and portable fallback`() {
        writeReport("a/b/c/index.html" to indexBytes)
        val report = workspace.resolve("report")
        val source = report.resolve("a/b/c/index.html")

        val anchored = assertInstanceOf(
            PublishHtmlPublished::class.java,
            publisher(RecordingSink()).capture(input(), report, listOf(source), allowSecureDirectoryStream = true),
        )
        val fallback = assertInstanceOf(
            PublishHtmlPublished::class.java,
            publisher(RecordingSink()).capture(input(), report, listOf(source), allowSecureDirectoryStream = false),
        )

        assertArrayEquals(indexBytes, readBack(anchored.entries.single().captureId))
        assertArrayEquals(indexBytes, readBack(fallback.entries.single().captureId))
    }

    @Test
    fun `source access denial is an infrastructure failure and never a missing report`() {
        writeReport("index.html" to indexBytes)
        val sink = RecordingSink()
        val source = workspace.resolve("report/index.html")
        val result = publisher(sink).capture(input(allowMissing = true), source.parent, listOf(source), openSource = {
            throw java.nio.file.AccessDeniedException(it.toString())
        })
        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.INFRASTRUCTURE, failed.failureKind)
        assertTrue(failed.message.contains("index.html"))
        assertTrue(sink.appended.none { it is HtmlReportPublished })
    }

    @Test
    fun `stream close failure is secondary and is not reported as cleanup`() {
        writeReport("index.html" to indexBytes)
        val source = workspace.resolve("report/index.html")
        val result = publisher(RecordingSink()).capture(input(), source.parent, listOf(source), openSource = {
            object : java.io.InputStream() {
                override fun read(): Int = throw java.io.IOException("primary read")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = throw java.io.IOException("primary read")
                override fun close() { throw java.io.IOException("private close detail") }
            }
        })
        val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertTrue(failure.message.contains("primary read"))
        assertTrue(failure.message.contains("secondary failure (IOException)"), failure.message)
        assertFalse(failure.message.contains("cleanup failed"), failure.message)
        assertFalse(failure.message.contains("private close detail"), failure.message)
    }

    @Test
    fun `cleanup failure inside publication refuses before a success event`() {
        writeReport("index.html" to indexBytes)
        val sink = RecordingSink()
        var calls = 0
        val result = publisher(sink).capture(input(), workspace.resolve("report"), listOf(workspace.resolve("report/index.html")), cleanup = { path ->
            if (calls++ == 0) throw java.nio.file.AccessDeniedException(path.toString())
            Files.walk(path).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        })
        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.INFRASTRUCTURE, failed.failureKind)
        assertTrue(failed.message.contains("failed"))
        assertTrue(sink.appended.none { it is HtmlReportPublished })
        assertEquals(2, calls)
    }

    @Test
    fun `persistent cleanup failure reports the residue and emits no success`() {
        writeReport("index.html" to indexBytes)
        val sink = RecordingSink()
        val source = workspace.resolve("report/index.html")
        var residue: Path? = null
        try {
            val result = publisher(sink).capture(input(), source.parent, listOf(source), cleanup = { path ->
                residue = path
                throw java.nio.file.AccessDeniedException(path.toString())
            })
            val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
            assertEquals(FailureKind.INFRASTRUCTURE, failure.failureKind)
            assertTrue(failure.message.contains("cleanup failed"), failure.message)
            assertTrue(failure.message.contains("AccessDeniedException"), failure.message)
            assertFalse(failure.message.contains(requireNotNull(residue).toString()), failure.message)
            assertTrue(Files.exists(residue))
            assertTrue(sink.appended.none { it is HtmlReportPublished })
        } finally {
            residue?.let { path ->
                if (Files.exists(path)) Files.walk(path).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }

    @Test
    fun `cleanup failure preserves an earlier capture failure inside publication`() {
        writeReport("index.html" to indexBytes)
        val sink = RecordingSink()
        val missing = workspace.resolve("report/missing.html")
        val result = publisher(sink).capture(input(), workspace.resolve("report"), listOf(missing), cleanup = {
            throw java.nio.file.AccessDeniedException("cleanup-denied")
        })
        val failed = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.INFRASTRUCTURE, failed.failureKind)
        assertTrue(failed.message.contains("missing.html"), failed.message)
        assertTrue(failed.message.contains("cleanup failed (AccessDeniedException)"), failed.message)
        assertFalse(failed.message.contains("cleanup-denied"), failed.message)
        assertTrue(sink.appended.none { it is HtmlReportPublished })
    }

    @Test
    fun `cleanup failure preserves the original refusal`() {
        val original = ArchiveCaptureRefusal("byte limit")
        val cleanup = java.io.IOException("cleanup denied")
        suppressCleanupFailure(original) { throw cleanup }
        assertEquals("byte limit", original.message)
        assertEquals(1, original.suppressed.size)
        assertInstanceOf(HtmlCleanupFailure::class.java, original.suppressed.single())
        assertEquals(cleanup, original.suppressed.single().cause)
    }

    @Test
    fun `a bundle without an index declares no entry point and receives no generated page`() {
        writeReport("page.html" to indexBytes)
        val sink = RecordingSink()

        val published = assertInstanceOf(
            PublishHtmlPublished::class.java,
            publisher(sink).publish(input()),
        )

        assertEquals(emptyList<String>(), published.entryPoints)
        assertEquals(listOf("page.html"), published.entries.map { it.relPath })
        assertFalse(Files.exists(Path.of(published.targetPath, "index.html")))
        // The wire declares the same fallback the result does: no entry point, and the
        // entries the viewer lists for itself.
        val event = sink.appended.filterIsInstance<HtmlReportPublished>().single()
        assertEquals(emptyList<String>(), event.entryPoints)
        assertEquals(listOf("page.html"), event.entries.map { it.relPath })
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
    fun `glob ignores an unrelated broken link and still selects a valid linked file`() {
        writeReport("page.html" to indexBytes)
        val root = workspace.resolve("report")
        Files.createSymbolicLink(root.resolve("broken.txt"), Path.of("missing.txt"))
        Files.createSymbolicLink(root.resolve("linked.html"), Path.of("page.html"))
        val matched = dev.rubentxu.pipeline.v2.artefacts.local.AntStyleGlob("*.html").match(root)
        assertEquals(listOf("linked.html", "page.html"), matched.map { it.fileName.toString() })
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
    fun `a growing source is refused while staging before excess bytes are written`() {
        writeReport("a.html" to "abc".toByteArray())
        val source = workspace.resolve("report/a.html")
        val staging = Files.createDirectory(tempDir.resolve("staging"))
        val adapter = publisher(RecordingSink(), PublishHtmlLimits(maxFileBytes = 4))
        org.junit.jupiter.api.assertThrows<ArchiveCaptureRefusal> {
            adapter.stageWithinLimits(workspace.resolve("report"), listOf(source), staging) { path ->
                object : java.io.FilterInputStream(Files.newInputStream(path)) {
                    var grew = false
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        val count = super.read(bytes, offset, length)
                        if (!grew && count > 0) {
                            grew = true
                            Files.writeString(path, "de", java.nio.file.StandardOpenOption.APPEND)
                        }
                        return count
                    }
                }
            }
        }
        assertEquals(5L, Files.size(source))
        assertFalse(Files.exists(staging), "refusal must remove the partially written snapshot")
    }

    @Test
    fun `a report at the exact file limit is published whole`() {
        writeReport("a.html" to indexBytes, "b.html" to cssBytes)

        val result = publisher(RecordingSink(), PublishHtmlLimits(maxFiles = 2)).publish(input())

        val published = assertInstanceOf(PublishHtmlPublished::class.java, result)
        assertEquals(listOf("a.html", "b.html"), published.entries.map { it.relPath })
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

    @Test
    fun `a report at the exact per-file and total byte limits is published whole`() {
        val tenBytes = "0123456789".toByteArray()
        writeReport("a.html" to tenBytes, "b.html" to tenBytes)

        val exact = publisher(
            RecordingSink(),
            PublishHtmlLimits(maxFiles = 2, maxFileBytes = 10L, maxTotalBytes = 20L),
        ).publish(input())

        val published = assertInstanceOf(PublishHtmlPublished::class.java, exact)
        assertEquals(listOf("a.html", "b.html"), published.entries.map { it.relPath })
        assertEquals(listOf(10L, 10L), published.entries.map { it.sizeBytes })

        val oneByteOverFile = publisher(
            RecordingSink(),
            PublishHtmlLimits(maxFiles = 2, maxFileBytes = 9L, maxTotalBytes = 20L),
        ).publish(input())
        val failedFile = assertInstanceOf(PublishHtmlFailed::class.java, oneByteOverFile)
        assertEquals(FailureKind.SCRIPT, failedFile.failureKind)
        assertTrue(failedFile.message.contains("per file"), failedFile.message)

        val oneByteOverTotal = publisher(
            RecordingSink(),
            PublishHtmlLimits(maxFiles = 2, maxFileBytes = 10L, maxTotalBytes = 19L),
        ).publish(input())
        val failedTotal = assertInstanceOf(PublishHtmlFailed::class.java, oneByteOverTotal)
        assertEquals(FailureKind.SCRIPT, failedTotal.failureKind)
        assertTrue(failedTotal.message.contains("in total"), failedTotal.message)
    }

    @Test
    fun `an unreadable subdirectory inside reportDir fails as infrastructure during real selection even when allowMissing is true`() {
        writeReport("index.html" to indexBytes, "private/secret.html" to cssBytes)
        val lockedSubdir = workspace.resolve("report/private")
        assertTrue(lockedSubdir.toFile().setExecutable(false) && lockedSubdir.toFile().setReadable(false))
        val sink = RecordingSink()
        try {
            val result = publisher(sink).publish(input(allowMissing = true))

            val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
            assertEquals(FailureKind.INFRASTRUCTURE, failure.failureKind)
            assertTrue(
                sink.appended.none { it is HtmlReportPublished || it is dev.rubentxu.pipeline.v2.events.HtmlReportSkipped },
            )
            assertEquals(emptyList<Path>(), captureRoots())
        } finally {
            lockedSubdir.toFile().setReadable(true)
            lockedSubdir.toFile().setExecutable(true)
        }
    }

    @Test
    fun `a tree that holds a link which cannot be captured is refused with its cause`() {
        Files.createDirectories(workspace.resolve("report"))
        Files.createSymbolicLink(workspace.resolve("report/broken.html"), Path.of("missing-target.html"))
        val sink = RecordingSink()

        val result = publisher(sink).publish(input(allowMissing = false))

        val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failure.failureKind)
        assertTrue(failure.message.contains("symlink"), failure.message)
        assertTrue(failure.message.contains("broken.html"), failure.message)
        assertTrue(
            sink.appended.none { it is HtmlReportPublished || it is dev.rubentxu.pipeline.v2.events.HtmlReportSkipped },
            "a refused publication emits neither a publication nor a skip",
        )
        assertEquals(emptyList<Path>(), captureRoots())
    }

    @Test
    fun `allowMissing does not turn a link the publication cannot capture into a skip`() {
        Files.createDirectories(workspace.resolve("report"))
        Files.createSymbolicLink(workspace.resolve("report/broken.html"), Path.of("missing-target.html"))
        val sink = RecordingSink()

        val result = publisher(sink).publish(input(allowMissing = true))

        val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failure.failureKind)
        assertTrue(failure.message.contains("symlink"), failure.message)
        assertTrue(
            sink.appended.none { it is dev.rubentxu.pipeline.v2.events.HtmlReportSkipped },
            "an entry that cannot be captured is not an absence, so it is not skipped",
        )
        assertTrue(sink.appended.none { it is HtmlReportPublished })
        assertEquals(emptyList<Path>(), captureRoots())
    }

    @Test
    fun `a tree that holds a link to a directory is refused with its cause instead of publishing it in part`() {
        writeReport("index.html" to indexBytes)
        val outside = Files.createDirectory(tempDir.resolve("outside"))
        Files.writeString(outside.resolve("secret.html"), "outside")
        Files.createSymbolicLink(workspace.resolve("report/linked"), outside)
        val sink = RecordingSink()

        val result = publisher(sink).publish(input())

        val failure = assertInstanceOf(PublishHtmlFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failure.failureKind)
        assertTrue(failure.message.contains("symlink"), failure.message)
        assertTrue(failure.message.contains("linked"), failure.message)
        assertTrue(sink.appended.none { it is HtmlReportPublished })
        assertEquals(emptyList<Path>(), captureRoots())
    }

    @Test
    fun `a tree of regular files is published whole with its index, its relative resources, its identity and its budget`() {
        writeReport("index.html" to indexBytes, "style.css" to cssBytes, "img/logo.png" to pngBytes)
        val sink = RecordingSink()
        val adapter = publisher(sink, PublishHtmlLimits(maxFiles = 3, maxFileBytes = 1024, maxTotalBytes = 1024))

        val published = assertInstanceOf(PublishHtmlPublished::class.java, adapter.publish(input()))

        assertEquals(listOf("img/logo.png", "index.html", "style.css"), published.entries.map { it.relPath })
        assertEquals(listOf("index.html"), published.entryPoints)
        assertTrue(published.publicationId.isNotBlank())
        assertTrue(published.entries.sumOf { it.sizeBytes } <= 1024, "the publication stayed inside its budget")
        val event = sink.appended.filterIsInstance<HtmlReportPublished>().single()
        assertEquals(published.entryPoints, event.entryPoints)
        assertEquals(published.entries, event.entries)
    }
}
