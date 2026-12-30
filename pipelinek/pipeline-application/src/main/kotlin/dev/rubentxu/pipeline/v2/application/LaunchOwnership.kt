package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The ownership of ONE start: the slot it took, the broker it opened and the
 * claim it made, from the moment the slot is taken until the child is over.
 *
 * ## The states, and who may move between them
 *
 * A launch is PREPARED while the caller still owns it: preparation may fail,
 * and [failBeforeTransfer] gives everything back. Once the child thread is
 * started the launch is OWNED BY THE CHILD, and only the thread that watches
 * the child gives the slot and the broker back, when the child is over. A
 * launch that is already closed answers every later transition with false:
 * the second caller is not a second release, it is a no-op that says so.
 *
 * ## Exactly once, and the first cause preserved
 *
 * The slot, the broker and the claim are settled through compare-and-set
 * guards, so racing callers —preparation failing while the child thread
 * ends, a refusal recorded while the timeout fires— settle each of them one
 * time and one time only. A cleanup step that itself fails does not replace
 * the refusal the caller already holds, and does not skip the steps behind
 * it: the first cause is the one in the refusal, and the rest of the cleanup
 * still runs. The failure is told, once, to the diagnosis the ownership was
 * given: the step that failed and the kind of failure, never its message.
 * A cleanup failure is not the refusal the caller holds, and the two must
 * stay distinguishable for whoever reads the diagnosis.
 *
 * ## The claim is settled apart from the slot and the broker
 *
 * A run that was launched and then refused, or that did not own itself in
 * time, fails its claim while its slot and its broker still belong to the
 * child thread: the child is stopped through the port, and the thread that
 * watches it is the one that gives the slot and the broker back. Failing the
 * claim here must not give them back early, and giving them back at the end
 * must not fail a claim that was already completed.
 *
 * The ownership itself knows only the key of the claim (null when the
 * client chose none) and the four settlements it performs through the
 * functions it was given: releasing the claim with its refusal, completing
 * it with the record of the start, giving the slot of the budget back, and
 * closing the broker of the run when it had one.
 */
internal class LaunchOwnership(
    private val key: String?,
    private val failClaimOf: (String, ServiceRefusal) -> Unit,
    private val completeClaimOf: (String, ServiceStartRecord) -> Unit,
    private val releaseSlotOf: () -> Unit,
    private val closeLeaseOf: (RunBrokerLease?) -> Unit,
    private val onCleanupFailure: (CleanupFailure) -> Unit = {},
) {

    /** Where the launch stands between prepared, owned by the child and closed. */
    private enum class Stage {
        Prepared,
        OwnedByChild,
        Closed,
    }

    /** The stage of the launch, moved only by compare-and-set. */
    private val stage = AtomicReference(Stage.Prepared)

    /** Whether the claim was already failed or completed. */
    private val claimSettled = AtomicBoolean(false)

    /** Whether the slot was already given back. */
    private val slotReleased = AtomicBoolean(false)

    /** Whether the broker was already closed. */
    private val leaseClosed = AtomicBoolean(false)

    /** The broker of the run, attached when it is opened and before anything may close it. */
    @Volatile
    private var lease: RunBrokerLease? = null

    /**
     * Takes the broker [opened] into this ownership.
     *
     * Attachment happens in the launch order —after the broker opened and
     * before the argv that names it—, so a closing that follows always finds
     * the lease. One that somehow arrives first is answered here: a broker
     * attached to an ownership that is already closed is closed at once,
     * never kept by a launch that is over.
     */
    fun attachLease(opened: RunBrokerLease?) {
        lease = opened
        if (opened != null && leaseClosed.get()) closeQuietly(opened)
    }

    /**
     * Says the child thread owns the launch from now on.
     *
     * True when this call made the move; false when the launch was already
     * closed, which means the child ended before the move was recorded and
     * its own thread has already given the slot and the broker back.
     */
    fun transferToChild(): Boolean = stage.compareAndSet(Stage.Prepared, Stage.OwnedByChild)

    /**
     * Gives back everything a launch that never transferred still holds.
     *
     * The broker is closed first, then the slot is given back, then the
     * claim is released with [refusal]: the same order the separate paths
     * took before this ownership existed. Only the caller that moves the
     * launch to closed does any of it, and only when the child never took
     * it: after the transfer this is a no-op, because the child thread is
     * the one that gives the slot and the broker back.
     */
    fun failBeforeTransfer(refusal: ServiceRefusal): Boolean {
        if (!stage.compareAndSet(Stage.Prepared, Stage.Closed)) return false
        closeLeaseOnce()
        releaseSlotOnce()
        failClaim(refusal)
        return true
    }

    /**
     * Releases the claim with [refusal], exactly once.
     *
     * False when the claim was already settled —completed by a receipt that
     * proved the run owns itself, or failed by an earlier refusal—: a claim
     * settled twice would tell a waiting caller one fact and then another.
     */
    fun failClaim(refusal: ServiceRefusal): Boolean {
        if (!claimSettled.compareAndSet(false, true)) return false
        val claimKey = key ?: return true
        try {
            failClaimOf(claimKey, refusal)
        } catch (failure: Exception) {
            reportCleanupFailure("fail-claim", failure)
            // The refusal is already the caller's answer; a registry that
            // cannot record it must not replace it with an exception, nor
            // unsettle a claim the caller has already been told about.
        }
        return true
    }

    /**
     * Completes the claim with [record], exactly once.
     *
     * A completion that itself fails is NOT settled: the launch is already
     * out —the child launched— so the caller answers for that failure, and
     * failing the claim afterwards has to stay possible. The failure is
     * thrown back to the caller that owns the recording, never swallowed.
     */
    fun completeClaim(record: ServiceStartRecord): Boolean {
        if (!claimSettled.compareAndSet(false, true)) return false
        val claimKey = key ?: return true
        try {
            completeClaimOf(claimKey, record)
        } catch (failure: Exception) {
            claimSettled.set(false)
            throw failure
        }
        return true
    }

    /** Closes the broker of the run, exactly once and in whichever state the launch stands. */
    fun closeLeaseOnce() {
        if (!leaseClosed.compareAndSet(false, true)) return
        closeQuietly(lease)
    }

    /**
     * Gives the slot of the budget back, exactly once.
     *
     * Giving it back also closes the launch: a slot returned by the thread
     * that watches the child is the last fact of the launch, and a caller
     * that arrives afterwards with a failure before transfer finds the
     * launch closed and the slot already back.
     */
    fun releaseSlotOnce() {
        if (!slotReleased.compareAndSet(false, true)) return
        try {
            releaseSlotOf()
        } catch (failure: Exception) {
            reportCleanupFailure("release-slot", failure)
            // A budget that cannot count back must not skip the facts that
            // follow it in the caller, and must not be counted twice either.
        }
        markClosed()
    }

    /**
     * Closes a broker without letting its failure replace the fact being settled.
     *
     * The failure is told as a cleanup diagnosis for closing the broker:
     * what a broker that cannot be closed leaves is swept at the next
     * start, and failing here would skip the facts behind it — but
     * absorbing the failure must not erase that it happened.
     */
    private fun closeQuietly(opened: RunBrokerLease?) {
        try {
            closeLeaseOf(opened)
        } catch (failure: RunBrokerCloseException) {
            // Each step the closing attempted is told apart: a broker that would not stop,
            // a directory left for the next sweep and a provider that would not close are
            // three diagnoses, not one that names none of them.
            failure.failures.forEach { step ->
                reportCleanupFailure("close-lease:${step.step}", step.kind)
            }
        } catch (failure: Exception) {
            reportCleanupFailure("close-lease", failure)
        }
    }

    /**
     * Tells one absorbed cleanup failure to the diagnosis sink.
     *
     * Only the step and the KIND of the failure travel: the message is
     * left behind on purpose, because it may carry what no diagnosis
     * should repeat. A sink that itself fails is absorbed here — the
     * settlement that absorbed [failure] still has to be completed by
     * its caller, and a broken diagnosis must not skip the facts behind
     * this settlement either.
     */
    private fun reportCleanupFailure(operation: String, failure: Exception) {
        reportCleanupFailure(operation, failure.javaClass.simpleName)
    }

    private fun reportCleanupFailure(operation: String, kind: String) {
        try {
            onCleanupFailure(CleanupFailure(operation, kind))
        } catch (_: Exception) {
            // The closing that absorbed the failure goes on without it.
        }
    }

    /** Moves the launch to closed from whichever stage it still stands in. */
    private fun markClosed() {
        while (true) {
            val current = stage.get()
            if (current == Stage.Closed || stage.compareAndSet(current, Stage.Closed)) return
        }
    }
}
