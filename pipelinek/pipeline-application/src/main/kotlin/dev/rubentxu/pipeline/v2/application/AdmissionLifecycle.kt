package dev.rubentxu.pipeline.v2.application

import java.util.concurrent.atomic.AtomicBoolean

/**
 * The admission of a service: who may start, and when the last accepted work drained.
 *
 * One lock owns the whole admission —the lifecycle, the startup reservations and the launch
 * gate— so that a closing and a start racing each other settle in one order: a start either
 * takes its reservation while the admission is open, or it is refused; it never slips between
 * the closing's first step and its joins. The lock is held only for the bookkeeping: taking
 * or giving back a reservation, moving the lifecycle, registering and starting a child
 * thread. The preparation, the joins and every other effect happen outside it, because
 * holding it across IO would block every start and every closing behind one slow step.
 *
 * ## Reservations and the launch gate
 *
 * A start reserves its place before its preparation begins and gives the reservation back
 * exactly once: when the child thread takes the launch, or when the start ends without one.
 * The reservation is what a closing waits for, and what its launch gate judges: registering
 * the child thread and starting it is one step under the lock, so a closing either finds
 * that thread in the set it joins, or finds the admission already closing and the
 * reservation is revoked there instead of registering a thread behind the closing.
 *
 * ## The drain, told once and outside the lock
 *
 * The drain is told exactly once, by whichever thread ends the last accepted work: the
 * closing that finds nothing left, the child thread that ends last, or the reservation
 * given back last. Only the thread that moves the lifecycle from closing to closed tells,
 * and the telling itself happens outside the lock, because the guest told may do IO:
 * holding the lock across it would block every reservation behind the guest's work, and a
 * guest that re-enters the admission from another thread would wait on itself.
 *
 * Whether a child thread is still alive is asked of the given probe when the drain is
 * judged: it reads the supervisor's own thread set, because a child whose thread has
 * ended is gone even if its closing steps have not run yet, and a child whose thread
 * lives has not ended, whatever a stop already asked for.
 */
internal class AdmissionLifecycle(
    private val hasLiveChildren: () -> Boolean,
) {

    /** Where the admission stands: open, closing or closed. */
    private enum class Lifecycle {
        Open,
        Closing,
        Closed,
    }

    /** How the wait for the startup reservations to drain came to its end. */
    internal enum class ReservationDrain {
        /** Every reservation ended: launched or revoked. */
        Drained,

        /** The shared budget ran out with reservations still in flight. */
        DeadlineExceeded,

        /** The thread that waited was interrupted. */
        Interrupted,
    }

    /** What the launch gate answered for one child thread. */
    internal sealed interface ChildStart {

        /** The thread was registered and started under the admission lock. */
        data object Started : ChildStart

        /** The admission was already closing: nothing was registered or started. */
        data object RevokedByClosing : ChildStart

        /** Starting the thread failed; the registration was already undone. */
        data class Failed(val failure: Exception) : ChildStart
    }

    /** The lock that guards [lifecycle] and [startupReservations]. */
    private val lock = Any()

    /** Where the admission stands. Guarded by [lock]. */
    private var lifecycle = Lifecycle.Open

    /**
     * The starts in flight that have taken no child thread yet.
     *
     * A reservation is taken before the preparation starts and given back in exactly one of
     * two places: when the child thread takes the launch, or when the start ends without
     * one. Guarded by [lock].
     */
    private var startupReservations = 0

    /**
     * Whoever must be told, once, that the last accepted work drained.
     *
     * A guest, like the observation sink: its failure changes nothing that was already
     * settled, and the telling happens outside [lock].
     */
    @Volatile
    private var onDrained: () -> Unit = {}

    /**
     * Registers [action] as the one told when the last accepted work drains.
     *
     * The drain is told exactly once, by whichever thread ends it: the closing that finds
     * nothing left, the child thread that ends last, or the reservation that is revoked
     * last. Registering again replaces the earlier telling: an admission belongs to one
     * composition.
     *
     * @param action what the drain releases.
     */
    fun whenDrained(action: () -> Unit) {
        onDrained = action
    }

    /**
     * Whether a start is still in flight before its child thread exists.
     *
     * Such a start may still turn into a child that writes, so whoever closes the store
     * asks this beside the live-children probe: a closing admission revokes the reservation
     * at its launch gate, and only a reservation still counted here gets to decide whether
     * the store may be released yet.
     */
    fun hasPendingStartup(): Boolean = synchronized(lock) { startupReservations > 0 }

    /** How many starts are still in flight before their child thread exists. */
    fun pendingStartupCount(): Int = synchronized(lock) { startupReservations }

    /**
     * Takes a startup reservation, or says the admission is not open.
     *
     * The reservation is held across the whole preparation, which is IO and takes its time:
     * a closing that begins meanwhile finds the start counted here and revokes it at the
     * launch gate instead of missing it.
     *
     * @return the reservation, or null when the admission is closing or closed.
     */
    fun reserve(): Reservation? = synchronized(lock) {
        if (lifecycle != Lifecycle.Open) {
            null
        } else {
            startupReservations++
            Reservation()
        }
    }

    /**
     * Moves the admission from open to closing, before anything is joined.
     *
     * From here a start asked afterwards is refused at the door, and a start already in
     * flight revokes its reservation at the launch gate instead of registering a thread
     * behind the closing. Moving an admission that is already closing or closed changes
     * nothing.
     */
    fun beginClosing() {
        synchronized(lock) {
            if (lifecycle == Lifecycle.Open) lifecycle = Lifecycle.Closing
        }
    }

    /**
     * Registers and starts one child thread, or revokes it at the launch gate.
     *
     * Registering, starting and —when starting fails— undoing the registration are one step
     * under [lock], so a closing either finds this thread in the set it joins, or finds the
     * admission already closing and nothing is registered at all. Starting a thread is not
     * IO the lock has to wait on; everything behind it —the broker, the slot, the key— is
     * settled outside the lock by the caller.
     *
     * @param register bookkeeping that records the thread before it starts.
     * @param unregister bookkeeping that undoes [register] when [start] fails.
     * @param start starts the thread.
     * @return [ChildStart.Started], [ChildStart.RevokedByClosing] when the admission is not
     *   open, or [ChildStart.Failed] with the failure that starting raised.
     */
    fun tryStartChild(
        register: () -> Unit,
        unregister: () -> Unit,
        start: () -> Unit,
    ): ChildStart = synchronized(lock) {
        if (lifecycle != Lifecycle.Open) {
            ChildStart.RevokedByClosing
        } else {
            register()
            try {
                start()
                ChildStart.Started
            } catch (failure: Exception) {
                try {
                    unregister()
                } catch (_: Exception) {
                    // Nothing to undo is not a reason to skip the ownership.
                }
                ChildStart.Failed(failure)
            }
        }
    }

    /**
     * Tells the drain when this admission has nothing accepted left.
     *
     * The move to closed happens under [lock] —only the thread that moves it tells— and
     * the telling itself happens outside the lock, because the guest may do IO: holding
     * the lock across it would block every reservation behind the guest's work.
     */
    fun fireOnDrainedIfDrained() {
        val drained = synchronized(lock) {
            if (lifecycle == Lifecycle.Closing &&
                startupReservations == 0 &&
                !hasLiveChildren()
            ) {
                lifecycle = Lifecycle.Closed
                true
            } else {
                false
            }
        }
        if (drained) {
            try {
                onDrained()
            } catch (_: Exception) {
                // The drain was already told here; a guest that cannot take
                // the telling does not unsettle it.
            }
        }
    }

    /**
     * Waits until no startup reservation is in flight, until [deadlineMillis] in the
     * monotonic scale, or until this thread is interrupted.
     *
     * One wait for every reservation: giving one back notifies, and the count is judged
     * again under [lock]. A reservation that is still counted when the budget runs out is
     * not dropped —it revokes itself at the launch gate when its preparation resumes— it
     * is only told, by the caller, as the wait that could not drain it.
     *
     * @param deadlineMillis when the shared budget ends, in the monotonic scale.
     * @param remainingMillisOf the time left of the budget at a deadline, in the same scale.
     */
    fun awaitReservationsDrained(
        deadlineMillis: Long,
        remainingMillisOf: (deadlineMillis: Long) -> Long,
    ): ReservationDrain {
        synchronized(lock) {
            while (startupReservations > 0) {
                val remaining = remainingMillisOf(deadlineMillis)
                if (remaining <= 0L) return ReservationDrain.DeadlineExceeded
                try {
                    (lock as Object).wait(remaining)
                } catch (_: InterruptedException) {
                    return ReservationDrain.Interrupted
                }
            }
            return ReservationDrain.Drained
        }
    }

    /**
     * One start's hold on the admission, given back exactly once.
     *
     * Giving it back wakes a closing that is waiting for the drain: the reservation count
     * is the fact that wait judges under [lock]. A second giving-back is a no-op that
     * changes no count, so the caller that ends without a child and the child thread that
     * took the launch can never both give the same reservation back.
     */
    inner class Reservation {

        /** Whether this reservation was already given back. */
        private val released = AtomicBoolean(false)

        /** Gives the reservation back, once, and tells the drain if it was the last. */
        fun release() {
            if (!released.compareAndSet(false, true)) return
            synchronized(lock) {
                if (startupReservations > 0) startupReservations--
                (lock as Object).notifyAll()
            }
            fireOnDrainedIfDrained()
        }
    }
}
