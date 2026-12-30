package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.runtime.capture.BatchResult
import dev.rubentxu.pipeline.v2.runtime.capture.BatchTakeBack
import dev.rubentxu.pipeline.v2.runtime.capture.PreparedCapture
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import dev.rubentxu.pipeline.v2.runtime.capture.abandonBatch
import java.nio.file.Path

/**
 * What one capture placed in the retention tree.
 *
 * Every receipt in [receipts] resolves through the retained-capture store: the
 * announced set is the committed set. [pendingCleanup] names the stashed previous
 * visibles a committed batch could not remove: removing them reconciles the store,
 * and the captures stay valid either way. An empty list means nothing stayed behind.
 */
internal data class CommittedCapture(
    val receipts: List<CaptureReceipt>,
    val pendingCleanup: List<Path> = emptyList(),
    /**
     * Why the stashed previous visibles stayed behind, with the rest suppressed
     * after it. Null when nothing stayed behind: no diagnostic travels without
     * leftovers to diagnose.
     */
    val cleanupCause: Throwable? = null,
)

/**
 * Commits one prepared batch as a unit, or withdraws it whole.
 *
 * The contract is `PreparedCapture[]→Committed/Withdrawn`. Ownership of the
 * staged copies and of every digest address a preparation occupied transfers
 * to this transaction with the batch: committing publishes each entry under
 * its visible name or withdraws the whole set — records removed, previous
 * visibles restored, staged copies and unadopted addresses taken back — so
 * a batch never stands half-published, and abandoning takes back a batch
 * that never reached the commitment. The store serializes one namespace at
 * a time and this transaction adds no lock of its own: both exits reach the
 * store through its locked operations, so two transactions over one zone
 * never interleave their records and visibles.
 *
 * The commitment is the port [commitment] because the adapter entry that
 * owns it stays open for a test subclass to drive the withdrawal after a
 * preparation no failure could still stop, deterministically and at call
 * order; production binds the port to that entry, which delegates to the
 * store. The receipts are minted here from the committed entries
 * themselves: the transaction knows nothing of events, sinks or the
 * adapter that hosts it.
 */
internal class CaptureTransaction(
    private val store: RetainedCaptureStore,
    private val blobDir: Path,
    private val commitment: (staged: List<PreparedCapture>) -> BatchResult,
) {

    /**
     * Publishes [staged] as one batch and mints their receipts in order.
     *
     * A batch the store committed with cleanup still pending is a success:
     * every receipt resolves, and the leftovers and the cause that kept them
     * travel with the result instead of converting a published batch into a
     * failure. A withdrawn batch throws its cause with the take-back residue
     * and the conserved addresses suppressed after it, never instead of it.
     */
    fun commit(staged: List<PreparedCapture>): CommittedCapture =
        when (val outcome = commitment(staged)) {
            is BatchResult.Committed -> CommittedCapture(staged.map { verifiedReceipt(it) })
            is BatchResult.CommittedWithPendingCleanup -> CommittedCapture(
                staged.map { verifiedReceipt(it) },
                outcome.residue,
                outcome.cleanupCause,
            )
            is BatchResult.Withdrawn ->
                throw withdrawn(BatchTakeBack(outcome.residue, outcome.conserved), outcome.cause)
        }

    /**
     * Takes back a batch a failed preparation never committed.
     *
     * Only what the preparation staged so far is this transaction's to
     * remove: no record names it and no visible was touched, so the
     * take-back removes staged copies and unadopted addresses under the
     * store's commitment lock. Returns the [failure] to throw, carrying
     * what could not be taken back after it.
     */
    fun abandon(staged: List<PreparedCapture>, failure: Throwable): Throwable =
        withdrawn(store.abandonBatch(blobDir, staged, failure), failure)

    /**
     * Attaches what a take-back left behind after the cause that stopped the batch.
     *
     * The cause stays first and untouched: the residue and the conserved
     * addresses travel as suppressed entries so the boundary names what the
     * store could not take back without replacing the failure itself.
     */
    private fun withdrawn(takeBack: BatchTakeBack, cause: Throwable): Throwable {
        if (takeBack.residue.isNotEmpty()) cause.addSuppressed(ArchiveResiduePending(takeBack.residue))
        if (takeBack.conserved.isNotEmpty()) cause.addSuppressed(ConservedAddresses(takeBack.conserved))
        return cause
    }

    /**
     * Mints the receipt of a committed entry.
     *
     * The identity was minted while staging and travelled with the entry through
     * the commitment; the bytes it names are the ones the store re-validated
     * before writing the record, so the receipt states only what the retention
     * tree holds.
     */
    private fun verifiedReceipt(entry: PreparedCapture): CaptureReceipt =
        CaptureReceipt(
            captureId = ArtifactId(entry.captureId),
            runId = entry.runId,
            stageName = entry.stageName,
            name = ArtifactName(entry.name),
            blobId = BlobId(entry.sha256),
            size = entry.size,
        )
}
