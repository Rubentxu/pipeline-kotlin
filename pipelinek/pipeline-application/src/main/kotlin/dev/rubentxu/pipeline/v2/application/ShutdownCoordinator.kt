package dev.rubentxu.pipeline.v2.application

import kotlinx.coroutines.Job

/**
 * The stop of a service: ending every supervised child against one shared budget.
 *
 * ## What it owns
 *
 * The deadline of the stop, computed once from the monotonic clock; the cancellation of the
 * living jobs and the joins of the living threads against what is left of that deadline; the
 * interruption and the telling of every child and every startup reservation that outlives it;
 * and the serialization of two stops asked at once. A stop answers with a [DrainResult]: whether
 * the stopping thread itself was interrupted, and how many threads and reservations were still
 * standing when the budget ran out. The caller that stops the service reads only the side
 * effects —the children ended or kept, the diagnoses told, the drain fired— and the result
 * tells the same facts to whoever coordinates the stop.
 *
 * ## What it does not own
 *
 * The preparation of a start stays the only preparation, the admission —its reservations, its
 * closing and its drain— stays [AdmissionLifecycle]'s, and the living jobs and threads stay the
 * child supervisor's sets: this coordinator asks for copies of them when a stop begins and
 * again when it judges the survivors, and holds no lock of theirs while it joins, because a
 * join is a wait and holding a lock across a wait would block every start and every ending
 * behind it. The transfer is explicit: the admission is stopped first, so no new reservation
 * is taken behind the stop; then the jobs are cancelled, the threads are joined against the
 * shared deadline, the reservations still in flight are awaited against that same deadline,
 * and only then is the drain told, outside every lock of this coordinator.
 */
internal class ShutdownCoordinator(
    /**
     * How long a stop waits, in total, for every child thread to end and every reservation to
     * drain. It is a value so that a test can hold a smaller budget, and a clock advanced by
     * hand can spend it before the first join. Must not be negative.
     */
    private val shutdownWaitMillis: Long,
    /**
     * The monotonic clock the shared budget is measured with.
     *
     * Monotonic because the budget measures an elapsed time: a wall clock that jumps backwards
     * would hand the budget back, and one that jumps forwards would steal it.
     */
    private val monotonicMillis: () -> Long,
    /** Where each absorbed shutdown failure is told, by step and by kind. */
    private val recordCleanupFailure: (CleanupFailure) -> Unit,
    /** The admission stopped before the joins and asked, under the same deadline, to drain. */
    private val admissionLifecycle: AdmissionLifecycle,
    /** The jobs of the living children, copied so a stop can end them outside any lock. */
    private val liveJobsSnapshot: () -> List<Job>,
    /** The threads of the living children, copied so a stop can wait for them outside any lock. */
    private val liveThreadsSnapshot: () -> List<Thread>,
) {

    init {
        require(shutdownWaitMillis >= 0L) { "the shutdown wait cannot be negative" }
    }

    /**
     * What one stop found, and how it ended.
     *
     * [interrupted] is true when the thread that stopped the service was itself interrupted —
     * during a join or during the wait for the reservations— and says nothing about the
     * children: it is the caller's fact, told apart from a budget that ran out.
     * [survivingThreads] counts the child threads still alive when the joins ended, each of
     * which was interrupted and told. [pendingReservations] counts the starts still in flight
     * before their child thread exists when the wait ended, each of which was told and kept
     * counted. A result of no interruption, no survivors and no pending reservations is a
     * stop that drained everything.
     *
     * @property interrupted whether the stopping thread was interrupted.
     * @property survivingThreads how many child threads outlived the shared budget.
     * @property pendingReservations how many startup reservations outlived the shared budget.
     */
    internal data class DrainResult(
        val interrupted: Boolean,
        val survivingThreads: Int,
        val pendingReservations: Int,
    )

    /**
     * The lock that serializes two stops arriving at once.
     *
     * A stop can be asked for from the shutdown hook and from the end of the verb at the same
     * time. Without the lock, both would cancel the jobs and join the same threads against two
     * budgets computed apart; with it, the second stop waits for the first and then reads the
     * state the first left behind.
     */
    private val closeLock = Any()

    /**
     * Ends the runs this service supervises, against one shared deadline.
     *
     * A coordinator that leaves children behind when it stops is not coordinating a stop: the
     * cancellation goes to every living job, and the wait gives that cancellation the time it
     * needs before the process ends.
     *
     * ## The budget is one for every child
     *
     * The deadline is computed once, before the first child is joined, and each join only gets
     * what is left of it: a stop with four children waits the shared budget in total, not four
     * times that long. The budget a child spends waiting is spent for the children behind it,
     * and the reservations still in flight are awaited against the same deadline.
     *
     * ## What happens to a child that outlives the budget
     *
     * The child is interrupted, and told as a cleanup diagnosis, and it stays in the index: its
     * job, its thread and its supervision are not dropped, because the child has not ended and
     * dropping the record of it would classify a live child as closed with no evidence. A stop
     * asked again later joins what is left with a fresh budget, so the closing of such a child
     * is retried and never pronounced done early.
     *
     * ## What an interruption of the stop itself means
     *
     * The join that was interrupted stops joining the children behind it, the survivors get
     * the same treatment as any other child that outlived the budget, and the interrupt status
     * of the caller is restored before returning: the caller was interrupted, and that fact is
     * the caller's to read, not this stop's to swallow.
     *
     * ## The admission stops before the joins
     *
     * The first step moves the admission from open to closing, before any job is cancelled. A
     * start asked afterwards is refused at the door; a start already in flight keeps its
     * reservation until the launch gate, where the closing revokes it instead of letting it
     * register a thread behind this stop. The reservations still in flight share this same
     * budget: the stop waits for them in one wait, and whoever is left when it runs out is
     * told and kept counted —never dropped, because a dropped reservation would launch unseen.
     *
     * ## An interruption is told apart from the deadline
     *
     * A survivor of a budget that ran out is told as `ShutdownDeadlineExceeded`; a survivor of
     * a stop that was itself interrupted is told as `InterruptedException`. The two facts are
     * different —one is the children's, the other is the caller's— and the diagnosis keeps
     * them apart so a reader does not repay a machine for an interruption or an interruption
     * for a machine.
     *
     * ## The last ending tells the drain
     *
     * When the stop finds nothing left, the drain is told at once; when children or
     * reservations outlive it, the drain is told by whichever of them ends last, with no
     * further stop asked. The telling is once: only the thread that moves the admission to
     * closed tells it.
     *
     * @return what the stop found: its own interruption and whoever outlived the budget.
     */
    fun shutdown(): DrainResult = synchronized(closeLock) {
        // The admission stops BEFORE anything is joined: from here a
        // start still in flight revokes its reservation at the launch
        // gate instead of registering a thread behind this closing.
        admissionLifecycle.beginClosing()
        val deadline = monotonicMillis() + shutdownWaitMillis
        liveJobsSnapshot().forEach { it.cancel() }
        var interrupted = false
        for (thread in liveThreadsSnapshot()) {
            val remaining = shutdownRemainingMillis(deadline, monotonicMillis())
            if (remaining <= 0L) break
            try {
                thread.join(remaining)
            } catch (_: InterruptedException) {
                interrupted = true
                break
            }
        }
        val survivorKind = if (interrupted) "InterruptedException" else "ShutdownDeadlineExceeded"
        val survivors = liveThreadsSnapshot().filter { it.isAlive }
        survivors.forEach { survivor ->
            survivor.interrupt()
            recordCleanupFailure(CleanupFailure("shutdown-wait", survivorKind))
        }
        if (!interrupted && admissionLifecycle.hasPendingStartup()) {
            val drained = admissionLifecycle.awaitReservationsDrained(deadline) { waitedDeadline ->
                shutdownRemainingMillis(waitedDeadline, monotonicMillis())
            }
            if (drained == AdmissionLifecycle.ReservationDrain.Interrupted) {
                interrupted = true
            }
        }
        val pendingKind = if (interrupted) "InterruptedException" else "ShutdownDeadlineExceeded"
        val stillPending = admissionLifecycle.pendingStartupCount()
        repeat(stillPending) {
            recordCleanupFailure(CleanupFailure("shutdown-wait", pendingKind))
        }
        if (interrupted) Thread.currentThread().interrupt()
        admissionLifecycle.fireOnDrainedIfDrained()
        DrainResult(
            interrupted = interrupted,
            survivingThreads = survivors.size,
            pendingReservations = stillPending,
        )
    }

    internal companion object {
        /**
         * The time left of a shutdown budget that ends at [deadlineMillis].
         *
         * Zero when the budget is spent or overspent: a join is never handed a negative time,
         * and a budget already spent joins nobody.
         *
         * @param deadlineMillis when the shared budget ends, in the same monotonic scale as
         *   [nowMillis].
         * @param nowMillis the current monotonic reading.
         */
        internal fun shutdownRemainingMillis(deadlineMillis: Long, nowMillis: Long): Long =
            (deadlineMillis - nowMillis).coerceAtLeast(0L)
    }
}
