package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.runtime.capture.BatchResult
import dev.rubentxu.pipeline.v2.runtime.capture.PreparedCapture
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import dev.rubentxu.pipeline.v2.runtime.capture.commitBatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The transaction law of [CaptureTransaction], exercised without the archive around it.
 *
 * The promises are that a prepared batch commits as one unit with its receipts
 * minted in order, that a commitment failing on its second entry withdraws the
 * first whole — records removed, previous visible restored, residue named
 * after the cause — and that a batch a failed preparation abandons takes back
 * exactly what it staged. The interleavings are decided at the commitment
 * port, at call order, never by timing.
 */
class CaptureTransactionTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var workspace: Path
    private lateinit var controlRoot: Path
    private lateinit var artifactDir: Path
    private lateinit var blobDir: Path
    private lateinit var layout: StagingLayout
    private lateinit var store: RetainedCaptureStore

    @BeforeEach
    fun setUp() {
        workspace = Files.createDirectories(tempDir.resolve("workspace"))
        controlRoot = tempDir.resolve("control")
        artifactDir = Files.createDirectories(controlRoot.resolve("artefacts/run-1/stage-a"))
        blobDir = artifactDir.resolve(BLOB_ZONE)
        val retentionRoot = artifactDir.parent.parent.toRealPath()
        layout = StagingLayout(workspace, workspace.toRealPath(), artifactDir, blobDir, retentionRoot)
        store = RetainedCaptureStore(controlRoot)
    }

    private fun realStaging() = SecureStaging("run-1", "stage-a") { source, dest, expected, relativePath ->
        SecureStaging.copyVerified(source, dest, expected, relativePath)
    }

    private fun realTransaction() = CaptureTransaction(store, blobDir) { staged ->
        store.commitBatch(blobDir, staged)
    }

    private fun prepare(name: String, content: String): PreparedCapture {
        val source = Files.writeString(workspace.resolve(name), content)
        return realStaging().prepareOne(store, source, layout, null, 0L)
    }

    private fun recordIds(): Set<String> {
        val captures = blobDir.resolve("captures")
        if (Files.notExists(captures)) return emptySet()
        return Files.list(captures).use { records ->
            records.map { it.fileName.toString() }.toList().toSet()
        }
    }

    @Test
    fun `a prepared batch commits as one unit and mints its receipts in order`() {
        val first = prepare("a.txt", "a-bytes")
        val second = prepare("b.txt", "b-bytes")

        val committed = realTransaction().commit(listOf(first, second))

        assertEquals(listOf("a.txt", "b.txt"), committed.receipts.map { it.name.value })
        assertEquals(
            listOf(first.captureId, second.captureId),
            committed.receipts.map { it.captureId.value },
        )
        assertEquals(first.sha256, committed.receipts[0].blobId.value)
        assertEquals(second.sha256, committed.receipts[1].blobId.value)
        assertEquals(first.size, committed.receipts[0].size)
        assertEquals(second.size, committed.receipts[1].size)
        assertEquals("run-1", committed.receipts[0].runId)
        assertEquals("stage-a", committed.receipts[0].stageName)
        assertTrue(committed.pendingCleanup.isEmpty())
        assertNull(committed.cleanupCause)
        assertEquals("a-bytes", Files.readString(artifactDir.resolve("a.txt")))
        assertEquals("b-bytes", Files.readString(artifactDir.resolve("b.txt")))
        assertEquals(setOf(first.captureId, second.captureId), recordIds())
        assertTrue(Files.notExists(first.stagedVisible), "the commitment consumed the staged copy")
        assertTrue(Files.notExists(second.stagedVisible), "the commitment consumed the staged copy")
    }

    @Test
    fun `a commitment that fails on its second entry withdraws the first whole`() {
        val confirmed = prepare("a.txt", "version-one")
        realTransaction().commit(listOf(confirmed))
        val revised = prepare("a.txt", "version-two")
        val added = prepare("b.txt", "b-bytes")
        val residuePath = artifactDir.resolve(".backup-left-behind")
        val conservedPath = blobDir.resolve("conserved-address")
        val barrier = CaptureTransaction(store, blobDir) { staged ->
            // The second address vanishes at the commitment boundary: no
            // preparation failure could still stop this batch, so the
            // transaction must withdraw the first entry whole.
            Files.delete(staged[1].occupiedBlob ?: error("the second entry must own its address"))
            when (val outcome = store.commitBatch(blobDir, staged)) {
                is BatchResult.Withdrawn -> BatchResult.Withdrawn(
                    outcome.cause,
                    outcome.residue + listOf(residuePath),
                    outcome.conserved + listOf(conservedPath),
                )
                else -> outcome
            }
        }

        val failure = assertThrows(Exception::class.java) {
            barrier.commit(listOf(revised, added))
        }

        val message = requireNotNull(failure.message)
        assertTrue(message.contains("holds no capture"), message)
        assertEquals(
            setOf(confirmed.captureId),
            recordIds(),
            "the batch's own record is removed, the confirmed one stays",
        )
        assertEquals(
            "version-one",
            Files.readString(artifactDir.resolve("a.txt")),
            "the previous visible is restored byte for byte",
        )
        assertTrue(Files.notExists(artifactDir.resolve("b.txt")), "the withdrawn visible never becomes readable")
        assertTrue(Files.notExists(revised.stagedVisible), "the withdrawn staged copy is taken back")
        assertTrue(Files.notExists(added.stagedVisible), "the withdrawn staged copy is taken back")
        val residue = failure.suppressed.filterIsInstance<ArchiveResiduePending>().single()
        assertTrue(residuePath in residue.residue, "the residue travels after the cause: ${residue.residue}")
        val conserved = failure.suppressed.filterIsInstance<ConservedAddresses>().single()
        assertTrue(
            conservedPath in conserved.addresses,
            "the conserved addresses travel after the cause: ${conserved.addresses}",
        )
    }

    @Test
    fun `a committed batch with pending cleanup stays a success and declares its leftovers`() {
        val prepared = prepare("a.txt", "committed-bytes")
        val pending = artifactDir.resolve(".backup-left-behind")
        val cause = IOException("the store went away")
        val transaction = CaptureTransaction(store, blobDir) { staged ->
            when (val outcome = store.commitBatch(blobDir, staged)) {
                is BatchResult.Committed ->
                    BatchResult.CommittedWithPendingCleanup(outcome.captureIds, listOf(pending), cause)
                else -> outcome
            }
        }

        val outcome = transaction.commit(listOf(prepared))

        assertEquals(listOf(prepared.captureId), outcome.receipts.map { it.captureId.value })
        assertEquals(
            "committed-bytes",
            Files.readString(artifactDir.resolve("a.txt")),
            "the committed visible carries the bytes",
        )
        assertEquals(listOf(pending), outcome.pendingCleanup, "the leftovers stay declared as pending")
        assertSame(cause, outcome.cleanupCause, "the reason travels with the leftovers")
    }

    @Test
    fun `abandoning a batch a failed preparation stopped takes back what it staged`() {
        val first = prepare("a.txt", "a-bytes")
        val failingStaging = SecureStaging("run-1", "stage-a") { _, _, _, _ ->
            throw IOException("the second copy failed")
        }
        val secondSource = Files.writeString(workspace.resolve("b.txt"), "b-bytes")
        val failure = assertThrows(IOException::class.java) {
            failingStaging.prepareOne(store, secondSource, layout, null, 0L)
        }

        val thrown = realTransaction().abandon(listOf(first), failure)

        assertSame(failure, thrown, "the cause that stopped the preparation stays first")
        assertEquals("the second copy failed", requireNotNull(thrown.message))
        assertTrue(Files.notExists(first.stagedVisible), "the staged copy of the first entry is taken back")
        assertTrue(
            Files.notExists(first.occupiedBlob ?: error("the first entry must own its address")),
            "its unadopted address goes back",
        )
        assertTrue(Files.notExists(artifactDir.resolve("a.txt")), "nothing of the abandoned batch becomes readable")
        assertTrue(recordIds().isEmpty(), "no record names the abandoned batch")
    }
}
