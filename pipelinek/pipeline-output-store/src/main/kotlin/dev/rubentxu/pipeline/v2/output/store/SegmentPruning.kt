package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.PruneAuthorisation
import dev.rubentxu.pipeline.v2.output.PruneRefusal

/**
 * The pruning decision over facts already read: which directories, if any, still hold a run.
 *
 * The store keeps the per-stream locks and performs the deletion; this object only decides, so
 * the decision is exercised without a filesystem. One directory is decided by
 * [decideDirectoryRetention]: an answered consult with pins, or a substrate that could not be
 * read, retains it — "I could not find out" is not "there is nobody".
 *
 * For the run as a whole, the FIRST retained directory, in consultation order, decides: pinned
 * answers [PruneAuthorisation.Consulted] naming its first pin, unavailable answers
 * [PruneAuthorisation.Refused] with [PruneRefusal.SubstrateUnavailable]. Consultation stays
 * lazy, so answers after that directory are never read. No directory at all is refused as an
 * unknown run with a storage cause: the intent names a run, not a stream, so there is no
 * stream to name as unknown. Every directory deletable is [PruneAuthorisation.Granted].
 */
internal object SegmentPruning {

    /** May this one directory be deleted, given the answer to its pin consult? */
    fun directoryDecision(answer: DirectoryPinAnswer): DirectoryRetention =
        decideDirectoryRetention(answer)

    /** The run-level answer, from the consult answers in directory order. */
    fun runDecision(runId: String, answers: Sequence<DirectoryPinAnswer>): PruneAuthorisation {
        var consultedAny = false
        for (answer in answers) {
            consultedAny = true
            val decision = directoryDecision(answer)
            if (decision is DirectoryRetention.Retained) {
                return when (val hold = decision.hold) {
                    is RetentionHold.Pinned -> {
                        val first = hold.pins.first()
                        PruneAuthorisation.Consulted(
                            stream = first.stream,
                            range = first.range,
                            pinsAtConsult = hold.pins,
                        )
                    }
                    is RetentionHold.SubstrateUnavailable ->
                        PruneAuthorisation.Refused(PruneRefusal.SubstrateUnavailable)
                }
            }
        }
        return if (consultedAny) {
            PruneAuthorisation.Granted
        } else {
            PruneAuthorisation.Refused(PruneRefusal.StorageError("unknown run $runId"))
        }
    }
}
