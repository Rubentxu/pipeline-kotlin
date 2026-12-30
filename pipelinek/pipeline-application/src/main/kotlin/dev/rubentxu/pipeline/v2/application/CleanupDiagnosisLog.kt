package dev.rubentxu.pipeline.v2.application

import java.util.ArrayDeque

/**
 * One closing step that failed while a run was being closed, and was
 * absorbed so the closing could go on.
 *
 * [operation] names the step that was attempted —closing the broker,
 * giving the slot back, releasing the claim, publishing the archive,
 * closing the run, and so on— and [kind] is the simple name of the class
 * of the failure. The failure's MESSAGE is deliberately not carried: a
 * message may name a path, a credential or the content of a process, and
 * none of that belongs in a diagnosis. What the reader needs is that the
 * step was attempted and did not land, and of what kind it failed.
 *
 * A cleanup failure is not an operational one, and the two stay apart: an
 * operational failure —the claim that could not be completed, the child
 * that failed— travels to the caller that owns it and is never told here.
 * This type is only for the failures the closing absorbed on purpose, so
 * that absorbing them does not also erase them.
 *
 * @property operation the closing step that failed, by its fixed name.
 * @property kind the simple name of the failure's class.
 */
internal data class CleanupFailure(
    val operation: String,
    val kind: String,
)

/**
 * The bounded retention of the cleanup diagnoses of one service, and the
 * telling of each one to a sink.
 *
 * ## A ring, not a growing list
 *
 * A service that runs for months absorbs a failure now and then while a
 * broken step fails every time. A list that kept them all would grow
 * without bound for the life of the process, which is exactly the life a
 * service has. So the retention holds at most [capacity] diagnoses, the
 * newest ones: a diagnosis recorded at a full log displaces the oldest
 * retained one, and the displacement is counted in
 * [CleanupDiagnosis.discarded] rather than forgotten silently, so the
 * retained diagnoses plus the count are every diagnosis ever recorded.
 *
 * ## Keeping and telling are two steps, in that order
 *
 * [record] retains first and tells afterwards, outside the lock that
 * guards the retention: the diagnosis survives a sink that cannot take
 * it, and a slow or failing sink holds neither the writers behind it nor
 * the readers asking after the retention. A sink failure is absorbed
 * here for the same reason the reported failure was absorbed by the
 * closing: neither may skip the steps behind this one.
 *
 * ## Readers ask for a snapshot, never for the retention itself
 *
 * [snapshot] copies the retained diagnoses and reads the discard count
 * under the same lock, so the two halves a reader sees together were
 * true together: nothing recorded is in neither half, and nothing is in
 * both. The copy is at most [capacity] entries, so asking is bounded
 * work however long the service has been running.
 *
 * @property capacity how many diagnoses are retained at most; must be positive.
 * @property sink where each recorded diagnosis is also told, after it is retained.
 */
internal class CleanupDiagnosisLog(
    private val capacity: Int,
    private val sink: (CleanupFailure) -> Unit,
) {

    init {
        require(capacity > 0) { "the retention capacity must be positive" }
    }

    /** The lock that guards the retention together with its discard count. */
    private val lock = Any()

    /** The diagnoses retained, oldest first. Guarded by [lock]. */
    private val retained = ArrayDeque<CleanupFailure>()

    /** How many recordings displaced an older diagnosis. Guarded by [lock]. */
    private var discarded: Long = 0L

    /**
     * Retains [failure] —displacing the oldest retained diagnosis, and
     * counting the displacement, when the retention is full— and then
     * tells it to the sink.
     *
     * The telling happens outside [lock] and its failure is absorbed: a
     * reader is never waited on by a sink, and a sink that cannot take a
     * diagnosis never takes the closing steps behind this one with it.
     */
    fun record(failure: CleanupFailure) {
        synchronized(lock) {
            if (retained.size == capacity) {
                retained.removeFirst()
                discarded += 1L
            }
            retained.addLast(failure)
        }
        try {
            sink(failure)
        } catch (_: Exception) {
            // The diagnosis is already retained; the closing goes on.
        }
    }

    /** One consistent reading of the retention and its discard count. */
    fun snapshot(): CleanupDiagnosis = synchronized(lock) {
        CleanupDiagnosis(retained = retained.toList(), discarded = discarded)
    }
}

/**
 * What a reader can ask after about the closings this service absorbed.
 *
 * [retained] holds the newest diagnoses, in the order they were absorbed,
 * and never more than the retention that holds them. [discarded] counts
 * how many recorded diagnoses are no longer retained because a newer one
 * took their place: retained and discarded together are every diagnosis
 * ever recorded, so a reader can tell a quiet service from a service whose
 * closings keep failing into a full log — the second says so in its count
 * even though the early failures themselves are gone.
 *
 * @property retained the diagnoses still held, in the order they were absorbed.
 * @property discarded how many recorded diagnoses were displaced by newer ones.
 */
internal data class CleanupDiagnosis(
    val retained: List<CleanupFailure>,
    val discarded: Long,
)
