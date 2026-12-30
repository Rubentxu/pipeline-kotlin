package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionResult
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The children a service launches from a [ServiceStartPreparation.PreparedLaunch] and watches
 * until they end: their slot of the budget, their thread, their index by the run's own id and
 * the closing that runs when the child is over.
 *
 * ## The one transfer
 *
 * The slot of the budget, the broker of the run and the claim of its key travel together
 * inside one [LaunchOwnership] until the child thread takes the launch. Before that transfer
 * a failure gives each of them back through the ownership, exactly once; after it, the thread
 * that watches the child gives the broker and the slot back when the child is over, and the
 * start that launched it settles only the claim —completed by the receipt, or failed by the
 * refusal the start answers with. A child thread that cannot be started never takes the
 * transfer, so its start is settled before the transfer, by the same ownership, and never by
 * both owners.
 *
 * ## What it does not own
 *
 * The preparation of a start —checks, claim, admission of names, provider resolution,
 * directory, snapshots, broker and argv— stays with the preparation, and the admission of
 * starts, its reservations and its drain stay with [AdmissionLifecycle], whose launch gate
 * this class goes through when it registers and starts a child thread. The supervisor keeps
 * `start`, `end` and `close` as its facade and delegates the launch and the watch here.
 *
 * The port launches and ends the children, the registry claims, completes and releases
 * their keys, the preparation is asked for the launch and for the accepted answer of a
 * receipt that proved the run owns itself, the archive publisher publishes what a training
 * child wrote when the child ends, and the closer closes a run whose child ended without
 * a terminal. Where a cleanup failure absorbed while closing a child is told is also a
 * value, as is how a child thread is started: a test can fail the start of the thread and
 * watch the slot, the broker and the key go back exactly once without launching a child.
 */
internal class ChildSupervisor(
    private val port: DurableTaskRuntime,
    private val registry: ServiceStartRegistry,
    private val limits: ServiceStartLimits,
    private val preparation: ServiceStartPreparation,
    private val archivePublisher: ArchivePublisher,
    private val closer: SupervisedRunCloser,
    private val recordCleanupFailure: (CleanupFailure) -> Unit,
    private val startChildThread: (Thread) -> Unit = { thread -> thread.start() },
) {

    /** The children this service is watching right now, counted against the budget. */
    private val liveRuns = AtomicInteger(0)

    /** The monitor the state waits below sleep on, in slices. */
    private val stateMonitor = Any()

    /** The jobs of the children, so that a stop can end them. */
    private val liveJobs = ConcurrentHashMap.newKeySet<Job>()

    /** The threads of the children, so that a stop can WAIT for them. */
    private val liveThreads = ConcurrentHashMap.newKeySet<Thread>()

    /**
     * The admission of the children: their startup reservations, the closing and the drain.
     *
     * A start reserves its place while the admission is open and is revoked at the launch
     * gate when it is not; a closing moves the admission open to closing before it joins
     * anything, and the last accepted work to end moves it closing to closed. The live
     * children are asked of the thread set above, which this class owns.
     */
    internal val admissionLifecycle = AdmissionLifecycle(hasLiveChildren = { hasLiveSupervisedChildren() })

    /**
     * The children this service watches, by the RUN's own id.
     *
     * The index is by the id the CHILD minted, and not by the id of the
     * supervision, because the id the client knows is the run's: a client
     * that asks to cancel a run names the run, and the service has to be
     * able to find the child that runs it.
     *
     * The index is filled when the receipt arrives —that is the moment the
     * service learns the run's id— and it is emptied when the child ends.
     */
    private val supervised = ConcurrentHashMap<String, Supervision>()

    /**
     * How many supervised runs are alive right now.
     *
     * It is the state of the budget, and it is readable so that a test can
     * tell a budget that gives its slot back from one that leaks it: a
     * counter that is only observable through its effect is a counter whose
     * leak no test can see.
     */
    internal fun supervisedRunsInFlight(): Int = liveRuns.get()

    /**
     * Whether a child thread is still alive.
     *
     * The answer is read from the threads themselves and not from the
     * index: a child whose thread has ended is gone even if its closing
     * steps have not run yet, and a child whose thread lives has not
     * ended, whatever a stop already asked for. Whoever closes the store
     * of the service asks this first, because a watcher thread that lives
     * may still write the terminal of its run there.
     */
    internal fun hasLiveSupervisedChildren(): Boolean = liveThreads.any { it.isAlive }

    /**
     * Waits until no supervised run is in flight, in slices. False when the bound
     * of slices runs out first, so a wait on a state that never arrives fails
     * instead of hanging.
     */
    internal fun awaitNoSupervisedRunInFlight(): Boolean =
        awaitMonitorState(stateMonitor) { liveRuns.get() == 0 }

    /** The jobs of the living children, copied so that a stop can end them outside any lock. */
    internal fun liveJobsSnapshot(): List<Job> = liveJobs.toList()

    /** The threads of the living children, copied so that a stop can wait for them outside any lock. */
    internal fun liveThreadsSnapshot(): List<Thread> = liveThreads.toList()

    /**
     * The start proper, under a [reservation] the admission already took.
     *
     * The reservation is given back by the caller on every path that ends
     * without a child, and by [launchChild] at the transfer when the child
     * thread takes the launch: never twice, and never while a closing
     * still has to account for this start.
     */
    internal fun startReserved(
        request: ServiceStartRequest,
        reservation: AdmissionLifecycle.Reservation,
    ): ServiceStartOutcome {
        val prepared = when (val outcome = preparation.prepare(request)) {
            is ServiceStartPreparation.PreparationOutcome.Answered -> return outcome.outcome
            is ServiceStartPreparation.PreparationOutcome.Ready -> outcome.prepared
        }
        if (!takeSlot()) {
            if (prepared.key != null) registry.fail(prepared.key, ServiceRefusal.TooManySupervisedRuns)
            return ServiceStartOutcome.Refused(ServiceRefusal.TooManySupervisedRuns)
        }
        // From here the launch has an owner: the slot taken above, the broker
        // preparation may open and the claim the key carries are settled
        // through this ownership alone, exactly once each, by whichever path
        // closes the launch first.
        val ownership = LaunchOwnership(
            key = prepared.key,
            failClaimOf = { claimKey, refusal -> registry.fail(claimKey, refusal) },
            completeClaimOf = { claimKey, record -> registry.complete(claimKey, record) },
            releaseSlotOf = { liveRuns.decrementAndGet() },
            closeLeaseOf = { lease -> preparation.closeLease(lease) },
            onCleanupFailure = { failure -> recordCleanupFailure(failure) },
        )
        return when (val outcome = preparation.prepareLaunch(prepared, ownership)) {
            is ServiceStartPreparation.LaunchOutcome.Refused -> outcome.outcome
            is ServiceStartPreparation.LaunchOutcome.Prepared -> launchChild(outcome.launch, ownership, reservation)
        }
    }

    /**
     * Launches the prepared child and waits for it to own itself.
     *
     * ## Why the wait is here and not in the caller
     *
     * Because the answer of a start is the receipt of the child, and the
     * receipt arrives after the child took its lease. The preparation has
     * already decided that the request is admitted, that a slot was taken
     * and that directory, snapshots, broker and argv are made: from here on,
     * the only question is what the child said.
     */
    private fun launchChild(
        launch: ServiceStartPreparation.PreparedLaunch,
        ownership: LaunchOwnership,
        reservation: AdmissionLifecycle.Reservation,
    ): ServiceStartOutcome {
        val prepared = launch.prepared
        val digest = prepared.digest
        val correlationId = prepared.correlationId
        val configuration = prepared.configuration
        val delivered = prepared.delivered
        val training = launch.training
        val watcher = launch.watcher
        val supervisionId = launch.supervisionId
        val job = Job()
        val supervision = Supervision(job)
        val thread = Thread(
            { superviseChild(job, watcher, supervision, launch.taskRequest, training, ownership) },
            "pipelinek-supervisor-$supervisionId",
        )
        supervision.thread = thread
        thread.isDaemon = true
        // The launch gate: registering the thread and starting it is one
        // step under the admission lock, so a closing either finds this
        // thread in the set it joins, or finds the admission already
        // closing and this reservation is revoked here instead. Starting
        // a thread is not IO the lock has to wait on; everything behind
        // it —the broker, the slot, the key— is settled outside the lock.
        when (val gate = admissionLifecycle.tryStartChild(
            register = {
                liveJobs.add(job)
                liveThreads.add(thread)
            },
            unregister = {
                liveJobs.remove(job)
                liveThreads.remove(thread)
            },
            start = { startChildThread(thread) },
        )) {
            AdmissionLifecycle.ChildStart.Started -> Unit
            AdmissionLifecycle.ChildStart.RevokedByClosing -> {
                // The thread never ran, so nobody else will close the broker:
                // the ownership gives the broker, the slot and the key back,
                // each exactly once, and the caller gives the reservation back.
                val refusal = ServiceRefusal.RunStartRefused(
                    "the-service-is-closing",
                    "the service stopped while the run was starting",
                )
                ownership.failBeforeTransfer(refusal)
                return ServiceStartOutcome.Refused(refusal)
            }
            is AdmissionLifecycle.ChildStart.Failed -> {
                // The thread never ran, so nobody else will close the broker:
                // the ownership gives the broker, the slot and the key back,
                // each exactly once, and the registration was undone at the gate.
                val refusal = ServiceRefusal.RunStartRefused(
                    "the-child-could-not-be-launched",
                    gate.failure.message ?: "the run's process could not be started",
                )
                ownership.failBeforeTransfer(refusal)
                return ServiceStartOutcome.Refused(refusal)
            }
        }
        // The thread is running, and its finally is the one that gives the
        // broker and the slot back when the child is over. From here the
        // ownership only settles the claim: completed by the receipt, or
        // failed by the paths below.
        ownership.transferToChild()
        // The child thread is registered and running: the reservation has
        // become a live child, so it is given back here and the caller
        // does not count this start twice.
        reservation.release()

        val waited = try {
            watcher.await(limits.startDeadlineMillis)
        } catch (interrupted: InterruptedException) {
            // The thread that waits was interrupted, which happens when the
            // service is stopping. An interruption is NOT an answer, and an
            // answer that never arrives reads as a closed connection: the
            // request is refused with a name, the key is released, and the
            // child is stopped through the port.
            Thread.currentThread().interrupt()
            job.cancel()
            val refusal = ServiceRefusal.RunStartRefused(
                "the-start-was-interrupted",
                "the service stopped while the run was starting",
            )
            ownership.failClaim(refusal)
            return ServiceStartOutcome.Refused(refusal)
        } catch (failure: Exception) {
            // The wait itself failed without answering. The child thread
            // owns the launch from the transfer on, so the slot and the
            // broker are still that thread's to give back: what this path
            // owes is stopping the child through the port, failing the
            // claim with the first cause, and a refusal that names it —
            // never an exception that leaves the claim taken forever.
            job.cancel()
            val refusal = ServiceRefusal.RunStartRefused(
                "the-child-could-not-be-launched",
                failure.message ?: "the run's process could not be started",
            )
            ownership.failClaim(refusal)
            return ServiceStartOutcome.Refused(refusal)
        }

        return answerOfWaited(waited, job, supervision, ownership, prepared, correlationId, digest, configuration, delivered)
    }

    /**
     * The answer of a start once the wait for the receipt is over: the receipt is
     * believed, refused or stopped through the port, and a child that ended or
     * timed out before owning itself fails its claim with its cause named.
     */
    private fun answerOfWaited(
        waited: LaunchWatcher.Wait,
        job: Job,
        supervision: Supervision,
        ownership: LaunchOwnership,
        prepared: ServiceStartPreparation.PreparedStart,
        correlationId: String,
        digest: String,
        configuration: RunConfiguration,
        delivered: Map<String, String>,
    ): ServiceStartOutcome {
        return when (waited) {
            is LaunchWatcher.Wait.Receipt -> {
                when (val receipt = waited.receipt) {
                    is ServiceLaunchReceipt.Refused -> {
                        // The child is stopped through the PORT, exactly as in
                        // the deadline below: a run that will not own itself
                        // must not keep a slot of the budget nor run on with
                        // nobody waiting for it.
                        job.cancel()
                        val refusal = ServiceRefusal.RunStartRefused(
                            "the-run-refused",
                            "the run refused to start; the operator's log says why",
                        )
                        ownership.failClaim(refusal)
                        return ServiceStartOutcome.Refused(refusal)
                    }

                    ServiceLaunchReceipt.Invalid -> {
                        // A receipt that is not one the producer writes proves
                        // nothing about a launch: the child is stopped through
                        // the port, exactly as a refusal stops it, and the
                        // claim is failed with this cause and no other.
                        job.cancel()
                        val refusal = ServiceRefusal.RunStartRefused(
                            "the-receipt-is-invalid",
                            "the receipt of the launch is not one the producer writes; " +
                                "the operator's log says why",
                        )
                        ownership.failClaim(refusal)
                        return ServiceStartOutcome.Refused(refusal)
                    }

                    is ServiceLaunchReceipt.Launched -> {
                        val launched = receipt
                        if (launched.correlationId != correlationId) {
                            job.cancel()
                            val refusal = ServiceRefusal.RunStartRefused(
                                "the-receipt-is-not-ours",
                                "the receipt of the launch belongs to another request; " +
                                    "the operator's log says why",
                            )
                            ownership.failClaim(refusal)
                            return ServiceStartOutcome.Refused(refusal)
                        }
                        val record = ServiceStartRecord(
                            digest = digest,
                            runId = launched.runId,
                            correlationId = launched.correlationId,
                            ownerId = launched.ownerId,
                            startedAtMs = launched.startedAtMs,
                        )
                        // The run is now the one a client may ask to cancel, and
                        // this is the only moment the service learns the id it has
                        // to answer that ask with: the receipt carries the id the
                        // CHILD minted.
                        try {
                            supervision.launched(supervised, launched.runId)
                            ownership.completeClaim(record)
                            preparation.acceptedOf(record, configuration, delivered, prepared.paths.stashNames, prepared.binding.toolProvider)
                        } catch (failure: Exception) {
                            // The child HAS launched: an exception here is not a
                            // launch that never happened, and answering as if it
                            // were would leave a run nobody told the client about.
                            // The run is stopped through the port, exactly as the
                            // refusals above stop theirs, the claim is failed with
                            // the first cause, and the refusal says the launch
                            // could not be recorded.
                            job.cancel()
                            val refusal = ServiceRefusal.RunStartRefused(
                                "the-launch-could-not-be-recorded",
                                failure.message ?: "the run was launched but its start could not be recorded",
                            )
                            ownership.failClaim(refusal)
                            return ServiceStartOutcome.Refused(refusal)
                        }
                    }
                }
            }

            LaunchWatcher.Wait.Finished -> {
                val refusal = ServiceRefusal.RunStartRefused(
                    "the-child-died",
                    "the run ended before it owned itself; the operator's log says why",
                )
                ownership.failClaim(refusal)
                ServiceStartOutcome.Refused(refusal)
            }

            LaunchWatcher.Wait.TimedOut -> {
                // The child is stopped through the PORT, which kills the tree
                // it can see: a run that nobody is waiting for any more must
                // not keep a slot of the budget for ever.
                job.cancel()
                val refusal = ServiceRefusal.RunStartRefused(
                    "no-ownership-in-time",
                    "the run did not own itself in time; the operator's log says why",
                )
                ownership.failClaim(refusal)
                ServiceStartOutcome.Refused(refusal)
            }
        }
    }

    /**
     * The thread that waits for the child and keeps the service's own facts
     * true while the run is alive.
     *
     * The child's failure is the RUN's failure and not the service's: the
     * service keeps serving, and the run's own facts say what happened to
     * it. What the thread does NOT do is swallow the run's end: when the
     * child is over, the run is no longer one this service may end, and the
     * slot the budget gave to it goes back.
     *
     * The order inside the `finally` is the contract, because the two facts
     * are read by different hands: the budget answers "may the service start
     * another run?", and the index answers "is there a child to end?". A
     * budget that said "no run in flight" while the index still held the
     * child would let a second run start while the first one is still in the
     * index, and a cancellation arriving in that window would find a child
     * that is already dead.
     *
     * The broker of the run goes FIRST: a token that outlives the child opens
     * nothing, and a broker that cannot be closed must not keep the slot.
     */
    private fun superviseChild(
        job: Job,
        watcher: LaunchWatcher,
        supervision: Supervision,
        taskRequest: TaskExecutionRequest,
        training: Path?,
        ownership: LaunchOwnership,
    ) {
        var end: SupervisedRunEnd? = null
        try {
            val result = runBlocking(job) { port.execute(taskRequest, watcher) }
            end = endOf(result)
        } catch (_: CancellationException) {
            // The child was stopped from the outside: the job that watches it
            // was cancelled. The run's own terminal is written by whoever
            // asked for the stop, and NOT here.
            end = SupervisedRunEnd.Cancelled
        } catch (failure: Exception) {
            // The child's failure is the RUN's failure and not the service's.
            // The CAUSE travels with it: a run that closed without saying what
            // failed is a run whose reader has nowhere to look. The failure
            // that comes out of here is the one the port raised —a child whose
            // pipes broke, a control directory that was swept from under it—
            // and its own words are what name the resource that gave way.
            end = SupervisedRunEnd.Failed(causeOf(failure))
        } finally {
            // Every step is guarded on its own, so a failure in one cannot
            // skip the facts behind it: the cause of the end is already
            // settled in `end`, and the steps below are the facts the rest
            // of the service reads. Their ORDER is the contract above.
            //
            // The archive the child was writing is published BEFORE anything
            // else, because the child is already gone: the JVM wrote the
            // archive when it exited, and the file it wrote is whole.
            runCleanup("publish-archive") { archivePublisher.publish(training) }
            ownership.closeLeaseOnce()
            runCleanup("close-run") { closeRunWithoutTerminal(supervision, end) }
            runCleanup("supervision-over") { supervision.over(supervised) }
            runCleanup("remove-job") { liveJobs.remove(job) }
            runCleanup("remove-thread") { liveThreads.remove(Thread.currentThread()) }
            // The slot the budget gave to this run is given back through the
            // ownership, here and nowhere else once the child owns the
            // launch: one run, one slot, one decrement. A counter that is
            // incremented twice and decremented once is a budget that leaks,
            // and a budget that leaks refuses every run after the fourth.
            ownership.releaseSlotOnce()
            runCleanup("signal-finished") { watcher.signalFinished() }
            // The last fact of this child: if the supervisor is closing
            // and nothing accepted is left —no thread in the set any more,
            // this one included— the drain is told from here, after every
            // write this child owed is already settled above.
            admissionLifecycle.fireOnDrainedIfDrained()
        }
    }

    /**
     * Runs one step of the child's closing. A failure of the step is told
     * as a cleanup diagnosis for [operation], and nothing more.
     *
     * The step's own failure is not the run's failure —the end already
     * carries what failed in the child— and letting it escape would skip
     * every fact behind it in the closing order. What the step guards is
     * the ORDER, not the step: each helper keeps its own silence where it
     * already had one. The failure is recorded with the KIND of failure
     * and never with its message: the message may name a resource, a
     * credential or the content of a process, and none of that belongs in
     * the diagnosis. The diagnosis says that this step failed while
     * closing; the cause of the run's end stays where it was settled.
     */
    private fun runCleanup(operation: String, step: () -> Unit) {
        try {
            step()
        } catch (failure: Exception) {
            recordCleanupFailure(CleanupFailure(operation, failure.javaClass.simpleName))
            // The facts behind this one still have to be settled.
        }
    }

    /**
     * What failed, in the words of the failure itself.
     *
     * The KIND first, because it is the fact that does not depend on the
     * message being there: a failure with no message still says what kind of
     * failure it was. The message follows, when it says anything: it is the
     * part that names the resource —"error=0, Cannot allocate memory"— and
     * that is the part the reader of the run cannot do without.
     */
    private fun causeOf(failure: Exception): String {
        val kind = failure.javaClass.simpleName
        val message = failure.message?.trim().orEmpty()
        return if (message.isBlank()) kind else "$kind: $message"
    }

    /**
     * How the child ended, as the port says it.
     *
     * The port answers with a result and not with an exception when the child
     * ended on its own, and the result says WHICH of the three it was: the
     * watchdog killed it, somebody cancelled it, or it exited.
     */
    private fun endOf(result: TaskExecutionResult): SupervisedRunEnd = when {
        result.timedOut -> SupervisedRunEnd.TimedOut
        result.cancelled -> SupervisedRunEnd.Cancelled
        else -> SupervisedRunEnd.Ended(result.exitCode)
    }

    /**
     * Closes the run whose child ended WITHOUT a terminal.
     *
     * ## Why the run is closed HERE and not by the child
     *
     * Because the child that could not write its terminal is DEAD: the
     * watchdog kills it with a signal that gives the JVM no chance to write
     * anything, and a run whose writer is gone can never write its own
     * bookend. Such a run stays open for ever, and a client that waits for
     * its terminal waits for ever.
     *
     * ## Why the run that somebody asked to close is NOT closed here
     *
     * Because the cancel lane writes the terminal of the run it cancels,
     * through the control port and under the lease of the run. A supervisor
     * that wrote a second terminal for the same run would give the run two
     * truths about its own end, and the reader would take the last one it
     * sees. The flag is raised BEFORE the child is stopped, so the thread
     * that watches the child always sees it before it can close the run.
     *
     * ## Why a failure to close is not the service's failure
     *
     * Because the run is the one that is broken, not the service: a store
     * that refuses the write leaves the run open, and the operator sees that
     * in the store itself. The service keeps serving the other runs. The
     * failure is not swallowed HERE: it travels to the closing step that
     * called this one, which tells it as a cleanup diagnosis for this run
     * and goes on with the steps behind it.
     */
    private fun closeRunWithoutTerminal(supervision: Supervision, end: SupervisedRunEnd?) {
        val runId = supervision.runId() ?: return
        if (end == null || supervision.isClosedByRequest()) return
        closer.closeWithoutTerminal(runId, end)
    }

    /**
     * Takes a slot of the budget, or says there is none.
     *
     * The increment is atomic and the refusal undoes it, so two workers
     * racing for the last slot cannot both take it.
     */
    private fun takeSlot(): Boolean {
        val live = liveRuns.incrementAndGet()
        if (live <= limits.maxSupervisedRuns) return true
        liveRuns.decrementAndGet()
        return false
    }

    /**
     * Ends the child that runs [runId], and says whether there was one.
     *
     * ## Why the wait is here
     *
     * Because the durable terminal is written AFTER the child is gone, and
     * the port writes it only when the run's lease is free: the lease is
     * held by the child while the child lives, so a cancellation that did
     * not wait would be refused with "the lease is held by another" —the
     * truth, and a truth that would make the cancellation useless.
     *
     * The wait is BOUNDED: a child that does not die in time does not hold
     * the caller for ever, and the port says what it finds.
     *
     * ## Why the answer is a boolean and not a refusal
     *
     * Because there is nothing to refuse: a run this service does not
     * supervise has no child here, and the closing of such a run is the
     * port's business alone. The two halves of a cancellation are separate
     * facts, and this half says whether there was anything to end.
     */
    internal fun end(runId: String): Boolean {
        val supervision = supervised[runId] ?: return false
        // The run is being closed by the caller of this door, and that caller
        // writes the terminal of the run: the flag is raised BEFORE the child
        // is stopped, so the thread that watches the child does not write a
        // second terminal for a run that is being closed elsewhere.
        supervision.markClosedByRequest()
        // The child is ended through the PORT, which kills the tree it can
        // see: a run nobody waits for any more must not keep running.
        supervision.job.cancel()
        val thread = supervision.thread
        if (thread != null) {
            try {
                thread.join(ServiceRunSupervisor.CANCEL_WAIT_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }
}

/**
 * One child the service watches.
 *
 * ## What it holds
 *
 * The [job] that ends the child —through the port, which kills the tree it
 * can see— and the [thread] that waits for it, so that a cancellation can
 * WAIT for the child to be really gone.
 *
 * ## Why the run id is filled LATE
 *
 * Because the id a client names is the one the CHILD minted, and the child
 * mints it when it takes its lease: before the receipt arrives there is no
 * id to index by. The [launched] call is the moment the service learns it.
 *
 * ## Why the ending is a FLAG and not only a removal
 *
 * Because the two events race: a child can die before its receipt is read,
 * and a receipt that arrives after the child died would put a dead child
 * back into the index. The flag makes the removal and the registration
 * agree, whichever comes first.
 */
private class Supervision(
    /** The job that ends the child. */
    val job: Job,
) {

    /** The thread that waits for the child. */
    @Volatile
    var thread: Thread? = null

    /** The lock that guards [ended] and [runId]. */
    private val lock = Any()

    /** Whether the child is already over. */
    private var ended = false

    /** The id the child minted, when it has minted one. */
    private var runId: String? = null

    /** Whether somebody asked for this run to be closed. */
    private var closedByRequest = false

    /**
     * Records the id the child minted, and indexes the supervision by it.
     *
     * A child that is already over is NOT indexed: the receipt can arrive
     * after the child died, and a dead child in the index would be a
     * run the service would wait for.
     */
    fun launched(index: ConcurrentHashMap<String, Supervision>, childRunId: String) {
        synchronized(lock) {
            if (ended) return
            runId = childRunId
            index[childRunId] = this
        }
    }

    /**
     * Says that the child is over, and takes the supervision out of the index.
     */
    fun over(index: ConcurrentHashMap<String, Supervision>) {
        synchronized(lock) {
            ended = true
            runId?.let { index.remove(it, this) }
        }
    }

    /**
     * The id the child minted, when it has minted one.
     *
     * It is the id the CLIENT knows, and not the id of the supervision: the
     * run's own facts are under the id the child minted.
     */
    fun runId(): String? = synchronized(lock) { runId }

    /** Whether somebody asked for this run to be closed. */
    fun isClosedByRequest(): Boolean = synchronized(lock) { closedByRequest }

    /**
     * Says that somebody asked for this run to be closed.
     *
     * The flag is raised BEFORE the child is stopped, because the thread that
     * watches the child reads it AFTER the child is over: a flag raised
     * afterwards would arrive too late to keep the supervisor from writing a
     * second terminal for a run the cancel lane is closing.
     */
    fun markClosedByRequest() {
        synchronized(lock) { closedByRequest = true }
    }
}
