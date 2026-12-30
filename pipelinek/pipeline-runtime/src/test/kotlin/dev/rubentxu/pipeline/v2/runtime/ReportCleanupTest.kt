package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The cleanup of a refused publication at its own seam.
 *
 * The claim under trial: both removals succeed and leave nothing behind with
 * the primary cause first and nothing after it; a removal failure through
 * either port is suppressed after the primary cause and named in the refusal
 * reason without substituting it or leaking its detail, and never spares the
 * other removal; a secondary failure that is not a cleanup failure keeps its
 * own name; a missing snapshot is skipped while the zone is still discarded;
 * tree removal never follows a link out of the tree; the failed event carries
 * the run, stage, report and reason it was built from; and an unnameable
 * identity is refused with its reason while a nameable one is not. The
 * adapter rows exercise the same preservation end to end through the real
 * publication.
 */
class ReportCleanupTest {

    @TempDir
    lateinit var tempDir: Path

    private fun tree(name: String, vararg files: String): Path {
        val root = tempDir.resolve(name)
        Files.createDirectories(root)
        for (file in files) {
            val target = root.resolve(file)
            Files.createDirectories(target.parent)
            Files.writeString(target, "bytes of $file")
        }
        return root
    }

    private fun removeTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `both removals succeed and the primary cause stays first with nothing after it`() {
        val staging = tree("staging", "index.html")
        val zoneDir = tree("zone", "captured/index.html")
        val cause = IOException("capture failed")

        val result = ReportCleanup.cleanupAfterFailure(
            cause = cause,
            staging = staging,
            zoneDir = zoneDir,
            cleanup = ReportCleanup::deleteTree,
        )

        assertSame(cause, result.cause, "the primary cause is preserved untouched and first")
        assertEquals(0, cause.suppressed.size)
        assertEquals("", result.secondaryFailures)
        assertEquals("publishHTML 'site' failed: capture failed", result.refusalMessage("site"))
        assertFalse(Files.exists(staging), "the staging snapshot is removed")
        assertFalse(Files.exists(zoneDir), "the zone is discarded")
    }

    @Test
    fun `a discard failure does not substitute the primary cause`() {
        val staging = tree("staging", "index.html")
        val zoneDir = tree("zone", "captured/index.html")
        val cause = IOException("capture failed")
        try {
            val result = ReportCleanup.cleanupAfterFailure(
                cause = cause,
                staging = staging,
                zoneDir = zoneDir,
                cleanup = ReportCleanup::deleteTree,
                discard = { throw AccessDeniedException("discard-denied") },
            )

            assertSame(cause, result.cause, "the discard failure never replaces the primary cause")
            assertEquals("capture failed", cause.message)
            assertEquals(1, cause.suppressed.size)
            val suppressed = assertInstanceOf(HtmlCleanupFailure::class.java, cause.suppressed.single())
            assertInstanceOf(AccessDeniedException::class.java, suppressed.cause)
            assertEquals("; cleanup failed (AccessDeniedException)", result.secondaryFailures)
            assertEquals(
                "publishHTML 'site' failed: capture failed; cleanup failed (AccessDeniedException)",
                result.refusalMessage("site"),
            )
            assertFalse(result.refusalMessage("site").contains("discard-denied"), result.refusalMessage("site"))
            assertFalse(Files.exists(staging), "the staging removal still happened")
            assertTrue(Files.exists(zoneDir), "a discard that always fails leaves its residue named, not hidden")
        } finally {
            removeTree(zoneDir)
        }
    }

    @Test
    fun `a staging removal failure does not spare the zone`() {
        val staging = tree("staging", "index.html")
        val zoneDir = tree("zone", "captured/index.html")
        val cause = IOException("capture failed")
        try {
            val result = ReportCleanup.cleanupAfterFailure(
                cause = cause,
                staging = staging,
                zoneDir = zoneDir,
                cleanup = { throw IOException("staging-denied") },
            )

            assertSame(cause, result.cause)
            assertEquals(1, cause.suppressed.size)
            val suppressed = assertInstanceOf(HtmlCleanupFailure::class.java, cause.suppressed.single())
            assertInstanceOf(IOException::class.java, suppressed.cause)
            assertEquals("; cleanup failed (IOException)", result.secondaryFailures)
            assertFalse(Files.exists(zoneDir), "the zone discard is still attempted after the staging failure")
            assertTrue(Files.exists(staging), "a staging removal that always fails leaves its residue behind")
        } finally {
            removeTree(staging)
        }
    }

    @Test
    fun `both removal failures are reported after the primary cause in attempt order`() {
        val staging = tree("staging", "index.html")
        val zoneDir = tree("zone", "captured/index.html")
        val cause = IOException("capture failed")
        try {
            val result = ReportCleanup.cleanupAfterFailure(
                cause = cause,
                staging = staging,
                zoneDir = zoneDir,
                cleanup = { throw AccessDeniedException("staging-denied") },
                discard = { throw IOException("zone-denied") },
            )

            assertSame(cause, result.cause)
            assertEquals(2, cause.suppressed.size)
            assertInstanceOf(AccessDeniedException::class.java, cause.suppressed[0].cause)
            assertInstanceOf(IOException::class.java, cause.suppressed[1].cause)
            assertEquals(
                "; cleanup failed (AccessDeniedException); cleanup failed (IOException)",
                result.secondaryFailures,
            )
            assertEquals(
                "publishHTML 'site' failed: capture failed; " +
                    "cleanup failed (AccessDeniedException); cleanup failed (IOException)",
                result.refusalMessage("site"),
            )
            assertTrue(Files.exists(staging))
            assertTrue(Files.exists(zoneDir))
        } finally {
            removeTree(staging)
            removeTree(zoneDir)
        }
    }

    @Test
    fun `a secondary failure that is not a cleanup failure is reported as secondary`() {
        val staging = tree("staging", "index.html")
        val zoneDir = tree("zone", "captured/index.html")
        val cause = IOException("primary read")
        cause.addSuppressed(IOException("private close detail"))

        val result = ReportCleanup.cleanupAfterFailure(
            cause = cause,
            staging = staging,
            zoneDir = zoneDir,
            cleanup = ReportCleanup::deleteTree,
        )

        assertEquals("; secondary failure (IOException)", result.secondaryFailures)
        assertEquals("publishHTML 'site' failed: primary read; secondary failure (IOException)", result.refusalMessage("site"))
        assertFalse(result.refusalMessage("site").contains("cleanup failed"), result.refusalMessage("site"))
        assertFalse(result.refusalMessage("site").contains("private close detail"), result.refusalMessage("site"))
        assertFalse(Files.exists(staging))
        assertFalse(Files.exists(zoneDir))
    }

    @Test
    fun `a missing staging snapshot is skipped and the zone is still discarded`() {
        val zoneDir = tree("zone", "captured/index.html")
        val cause = IOException("capture failed")

        val result = ReportCleanup.cleanupAfterFailure(
            cause = cause,
            staging = null,
            zoneDir = zoneDir,
            cleanup = ReportCleanup::deleteTree,
        )

        assertSame(cause, result.cause)
        assertEquals(0, cause.suppressed.size)
        assertFalse(Files.exists(zoneDir))
    }

    @Test
    fun `deleteTree removes a nested tree without following a link out of it and a missing path is a no-op`() {
        val outside = tempDir.resolve("outside.txt")
        Files.writeString(outside, "keep me")
        val root = tree("tree", "a/b/c.txt", "top.txt")
        Files.createSymbolicLink(root.resolve("a/link.txt"), outside)

        ReportCleanup.deleteTree(root)

        assertFalse(Files.exists(root), "the nested tree is removed")
        assertTrue(Files.exists(outside), "the link target outside the tree survives")
        ReportCleanup.deleteTree(tempDir.resolve("absent"))
    }

    @Test
    fun `discardZone removes the zone tree`() {
        val zoneDir = tree("zone", "captured/index.html")

        ReportCleanup.discardZone(zoneDir)

        assertFalse(Files.exists(zoneDir))
    }

    @Test
    fun `the failed event carries the run stage report and reason it was built from`() {
        val input = PublishHtmlInput(name = "site", reportDir = "report", reportFiles = "**")

        val event = ReportCleanup.failedEvent(
            runIdString = "run-1",
            stageName = "stage-a",
            input = input,
            reason = "some reason",
            failureKind = FailureKind.SCRIPT,
        )

        assertTrue(event.eventId.isNotBlank())
        assertEquals("run-1", event.runId)
        assertEquals(0L, event.sequence)
        assertEquals("stage-a", event.stageName)
        assertEquals("site", event.reportName)
        assertEquals("report", event.reportDir)
        assertEquals(FailureKind.SCRIPT, event.failureKind)
        assertEquals("some reason", event.reason)
    }

    @Test
    fun `a nameable identity has no refusal and an unnameable one names why`() {
        assertNull(ReportCleanup.identityRefusal("run-1"))

        val reason = ReportCleanup.identityRefusal("RUN-1")

        assertTrue(
            reason.orEmpty().contains("cannot name a durable location"),
            "the refusal must name the reason it refuses, was: $reason",
        )
    }
}
