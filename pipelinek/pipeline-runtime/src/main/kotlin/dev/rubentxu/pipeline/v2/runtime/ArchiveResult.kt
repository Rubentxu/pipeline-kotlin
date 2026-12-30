package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import java.nio.file.Path

/**
 * The decision one finished capture hands to the archive seam.
 *
 * The contract is `CaptureResult→Events+Cleanup`. The decider receives
 * facts already read — the committed receipts, or the failure that
 * stopped the capture with what its cleanup left behind suppressed
 * after it — and returns the whole decision: the event the caller
 * appends and the result it returns. The caller performs the effect,
 * so deciding knows nothing of event sinks, run identity or the
 * publication identity the event carries. A cleanup failure never
 * replaces the cause that stopped the capture: the original message
 * stays first and what cleanup left behind is named after it.
 *
 * The cases are valid by construction. A committed batch either
 * cleaned up after itself ([Cleanup.Clean]) or still owes residue
 * together with the cause that kept it ([Cleanup.Pending]): pending
 * cleanup without its cause, or a cause without residue, is not a
 * state the decision can hold, so no consumer re-derives which of
 * the two travelled with a success.
 */
internal sealed interface ArchiveResult {

    /** A committed capture, with the cleanup it still owes, if any. */
    data class Archived(
        val receipts: List<CaptureReceipt>,
        val cleanup: Cleanup,
    ) : ArchiveResult

    /**
     * A capture the seam refuses, with every string the refusal is
     * announced and returned by: [reason] is the durable event's,
     * [message] is the typed result's, and [failureKind] says whose
     * refusal it is.
     */
    data class Refused(
        val failureKind: FailureKind,
        val reason: String,
        val message: String,
    ) : ArchiveResult

    /** What a committed batch still owes the store, if anything. */
    sealed interface Cleanup {

        /** Nothing stayed behind: no diagnostic travels. */
        data object Clean : Cleanup

        /**
         * Stashed paths a committed batch could not remove, with the
         * cause that kept them and the rest suppressed after it.
         * Removing them reconciles the store; the captures stay valid
         * either way.
         */
        data class Pending(
            val residue: List<Path>,
            val cause: Throwable,
        ) : Cleanup
    }
}

/**
 * Turns the facts of one finished capture into its [ArchiveResult].
 *
 * Pure and infra-free: equal facts decide equal results, so the
 * consumer can be compared case by case without a workspace, a store
 * or a sink — the adapter appends the decided event and returns the
 * decided result, and nothing else in the decision is left to it.
 */
internal object ArchiveResults {

    /** A selection the publication's own ceiling does not cover. */
    fun selectionExceeded(pattern: String, maxFiles: Int): ArchiveResult.Refused {
        val reason = "The selection for '$pattern' holds more than the ceiling of " +
            "$maxFiles files per capture; refusing to retain it"
        return ArchiveResult.Refused(
            failureKind = FailureKind.USER,
            reason = reason,
            message = "archiveArtifacts: $reason",
        )
    }

    /** A pattern the glob could not evaluate against the workspace. */
    fun globFailed(pattern: String, failure: Throwable): ArchiveResult.Refused =
        ArchiveResult.Refused(
            failureKind = FailureKind.SCRIPT,
            reason = "Glob pattern '$pattern' failed: ${failure.message}",
            message = "archiveArtifacts glob failed: ${failure.message}",
        )

    /** Nothing matched and the request refused an empty archive. */
    fun nothingMatched(pattern: String): ArchiveResult.Refused =
        ArchiveResult.Refused(
            failureKind = FailureKind.SCRIPT,
            reason = "No files matched glob pattern '$pattern' and allowEmptyArchive is false",
            message = "archiveArtifacts: no files matched '$pattern'",
        )

    /**
     * A committed batch and whatever cleanup it still owes.
     *
     * The residue and its cause travel together or not at all: a
     * batch that left paths behind but no cause for them breaks the
     * transaction's own promise, so the decision refuses to invent one.
     */
    fun captured(captured: CommittedCapture): ArchiveResult.Archived {
        val cleanup = if (captured.pendingCleanup.isEmpty()) {
            ArchiveResult.Cleanup.Clean
        } else {
            ArchiveResult.Cleanup.Pending(
                residue = captured.pendingCleanup,
                cause = requireNotNull(captured.cleanupCause),
            )
        }
        return ArchiveResult.Archived(receipts = captured.receipts, cleanup = cleanup)
    }

    /**
     * A capture that stopped, with what its cleanup left behind.
     *
     * The publication's own ceiling refuses as [FailureKind.USER] and
     * the reason travels in both strings; every other stop is the
     * script's failure, whose typed message keeps the cause alone
     * while the durable reason also names the residue. Either way the
     * cause stays first: what cleanup could not take back is appended
     * after it, never instead of it.
     */
    fun captureFailed(failure: Throwable): ArchiveResult.Refused {
        val reason = "Failed to archive: ${failure.message}${cleanupAppendix(failure)}"
        return if (failure is ArchiveBudgetRefusal) {
            ArchiveResult.Refused(
                failureKind = FailureKind.USER,
                reason = reason,
                message = "archiveArtifacts: ${failure.message}${cleanupAppendix(failure)}",
            )
        } else {
            ArchiveResult.Refused(
                failureKind = FailureKind.SCRIPT,
                reason = reason,
                message = "archiveArtifacts: failed to archive: ${failure.message}",
            )
        }
    }
}

/**
 * Names what a failed capture left behind, after the cause that stopped it.
 *
 * The primary message stays first and untouched: a cleanup that failed never replaces
 * the failure it followed. Each entry the discard attached names one leftover — retained
 * paths the store could not take back, or a cleanup step that failed — so the event and
 * the typed message carry the residue instead of dropping it where only a debugger
 * would find it.
 */
internal fun cleanupAppendix(failure: Throwable): String {
    if (failure.suppressed.isEmpty()) return ""
    val notes = failure.suppressed.map { suppressed ->
        val pending = suppressed as? ArchiveResiduePending
        val conserved = suppressed as? ConservedAddresses
        if (pending != null) {
            "could not take back ${pending.residue.size} retained path(s): " +
                pending.residue.joinToString()
        } else if (conserved != null) {
            requireNotNull(conserved.message)
        } else {
            "cleanup failed: ${suppressed.message ?: suppressed.javaClass.simpleName}"
        }
    }
    return " (${notes.joinToString("; ")})"
}
