package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path

/**
 * The decision law of [ArchiveResults], exercised without the archive around it.
 *
 * The promises are that equal facts decide equal results — the refusal
 * kind and both of its strings for every way a capture can stop, the
 * committed receipts with the cleanup they still owe for every way a
 * capture can land — and that a cleanup failure never replaces the
 * cause that stopped the capture: the original message stays first
 * and what cleanup left behind is named after it. No workspace, store
 * or sink is involved; the adapter that appends the decided event
 * and returns the decided result is compared against this table by
 * its own tests.
 */
class ArchiveResultTest {

    private fun receipt(name: String): CaptureReceipt = CaptureReceipt(
        captureId = ArtifactId("capture-$name"),
        runId = "run-1",
        stageName = "stage-a",
        name = ArtifactName(name),
        blobId = BlobId("a".repeat(64)),
        size = 3L,
    )

    @Test
    fun `a selection past the ceiling is refused as the publication ceiling`() {
        val decided = ArchiveResults.selectionExceeded("**/*.log", 50)

        assertEquals(FailureKind.USER, decided.failureKind)
        assertEquals(
            "The selection for '**/*.log' holds more than the ceiling of " +
                "50 files per capture; refusing to retain it",
            decided.reason,
        )
        assertEquals("archiveArtifacts: ${decided.reason}", decided.message)
    }

    @Test
    fun `a glob failure is a script failure naming the pattern`() {
        val decided = ArchiveResults.globFailed("*.txt", IOException("the tree moved"))

        assertEquals(FailureKind.SCRIPT, decided.failureKind)
        assertEquals("Glob pattern '*.txt' failed: the tree moved", decided.reason)
        assertEquals("archiveArtifacts glob failed: the tree moved", decided.message)
    }

    @Test
    fun `matching nothing while empty archives are refused is a script failure`() {
        val decided = ArchiveResults.nothingMatched("*.txt")

        assertEquals(FailureKind.SCRIPT, decided.failureKind)
        assertEquals(
            "No files matched glob pattern '*.txt' and allowEmptyArchive is false",
            decided.reason,
        )
        assertEquals("archiveArtifacts: no files matched '*.txt'", decided.message)
    }

    @Test
    fun `a committed batch that cleaned up after itself decides a clean archive`() {
        val committed = CommittedCapture(receipts = listOf(receipt("a.txt")))

        val decided = ArchiveResults.captured(committed)

        assertEquals(
            ArchiveResult.Archived(
                receipts = committed.receipts,
                cleanup = ArchiveResult.Cleanup.Clean,
            ),
            decided,
        )
    }

    @Test
    fun `a committed batch with residue decides pending cleanup carrying its cause`() {
        val cause = IOException("the store went away")
        val residue = listOf(Path.of("a-backup"))
        val committed = CommittedCapture(
            receipts = listOf(receipt("a.txt")),
            pendingCleanup = residue,
            cleanupCause = cause,
        )

        val decided = ArchiveResults.captured(committed)

        val cleanup = decided.cleanup as ArchiveResult.Cleanup.Pending
        assertEquals(residue, cleanup.residue)
        assertSame(cause, cleanup.cause, "the reason travels with the leftovers")
    }

    @Test
    fun `a budget refusal keeps the original cause first and names the residue after it`() {
        val primary = ArchiveBudgetRefusal("the set does not fit")
        primary.addSuppressed(IOException("the store went away"))
        primary.addSuppressed(ArchiveResiduePending(listOf(Path.of("a-blob"), Path.of("a-visible"))))

        val decided = ArchiveResults.captureFailed(primary)

        val appendix = " (cleanup failed: the store went away; " +
            "could not take back 2 retained path(s): a-blob, a-visible)"
        assertEquals(FailureKind.USER, decided.failureKind)
        assertEquals("Failed to archive: the set does not fit$appendix", decided.reason)
        assertEquals("archiveArtifacts: the set does not fit$appendix", decided.message)
        assertTrue(decided.reason.startsWith("Failed to archive: the set does not fit"))
    }

    @Test
    fun `a failed capture is a script failure whose reason names the conserved addresses`() {
        val primary = IllegalStateException("copying broke")
        primary.addSuppressed(ConservedAddresses(listOf(Path.of("an-address"))))

        val decided = ArchiveResults.captureFailed(primary)

        assertEquals(FailureKind.SCRIPT, decided.failureKind)
        assertEquals(
            "Failed to archive: copying broke " +
                "(kept 1 digest address(es) of uncertain ownership: an-address)",
            decided.reason,
        )
        assertEquals("archiveArtifacts: failed to archive: copying broke", decided.message)
    }

    @Test
    fun `a budget refusal with no cleanup leftovers carries no appendix`() {
        val decided = ArchiveResults.captureFailed(ArchiveBudgetRefusal("the set does not fit"))

        assertEquals(FailureKind.USER, decided.failureKind)
        assertEquals("Failed to archive: the set does not fit", decided.reason)
        assertEquals("archiveArtifacts: the set does not fit", decided.message)
    }
}
