package dev.rubentxu.pipeline.v2.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The admission of the service: reservations, closing and the drain.
 *
 * ## The guarantee under trial
 *
 * That a start holds its reservation only while the admission is open, that giving it
 * back twice never counts twice, that the closing revokes a start still in flight at
 * the launch gate instead of letting it register behind the closing, and that the drain
 * is told exactly once, by the last accepted work to end, never under the admission lock.
 *
 * ## The capacity this serves
 *
 * Whoever closes the store asks whether a start may still turn into a child that
 * writes, and whoever stops the service waits for the reservations in flight: both
 * answers are only true while the reservation is counted here, exactly once.
 *
 * ## Why barriers and not sleeps
 *
 * The races that matter are orderings —closing against reserving, releasing against
 * waiting, telling against re-entering— and a latch names the ordering instead of
 * hoping the scheduler finds it. Every wait is bounded, so a broken ordering fails
 * the row instead of hanging it.
 */
class AdmissionLifecycleTest {

    /** Whether a child thread is said to live, decided by the row. */
    private val childAlive = AtomicBoolean(false)

    /** The admission under trial, reading [childAlive] when it judges the drain. */
    private val admission = AdmissionLifecycle(hasLiveChildren = { childAlive.get() })

    @Test
    fun `a reservation is taken only while the admission is open`() {
        assertNotNull(admission.reserve(), "an open admission takes the reservation")

        admission.beginClosing()

        assertNull(admission.reserve(), "a closing admission takes no new reservation")
        assertEquals(1, admission.pendingStartupCount(), "the reservation taken stays counted")
        assertTrue(admission.hasPendingStartup(), "the start in flight is still pending")
    }

    @Test
    fun `giving a reservation back twice counts once`() {
        val first = admission.reserve()
        val second = admission.reserve()
        assertNotNull(first)
        assertNotNull(second)

        first!!.release()
        first.release()
        assertEquals(1, admission.pendingStartupCount(), "the second giving-back counted nothing")

        second!!.release()
        second.release()
        assertEquals(0, admission.pendingStartupCount(), "both reservations are given back")
        assertFalse(admission.hasPendingStartup(), "no start is pending any more")
    }

    @Test
    fun `the last reservation given back tells the drain exactly once`() {
        val drained = AtomicInteger(0)
        admission.whenDrained { drained.incrementAndGet() }
        val reservation = admission.reserve()
        assertNotNull(reservation)

        admission.beginClosing()
        reservation!!.release()

        assertEquals(1, drained.get(), "the drain was told by the last reservation")
        reservation.release()
        admission.fireOnDrainedIfDrained()
        assertEquals(1, drained.get(), "the drain is not told twice")
        assertNull(admission.reserve(), "a closed admission takes no reservation")
    }

    @Test
    fun `the drain is not told while a child still lives`() {
        val drained = AtomicInteger(0)
        admission.whenDrained { drained.incrementAndGet() }
        childAlive.set(true)
        val reservation = admission.reserve()
        assertNotNull(reservation)

        admission.beginClosing()
        reservation!!.release()

        assertEquals(0, drained.get(), "a live child holds the drain back")

        childAlive.set(false)
        admission.fireOnDrainedIfDrained()

        assertEquals(1, drained.get(), "the drain is told once no child lives")
    }

    @Test
    fun `the drain is told outside the admission lock`() {
        val reservation = admission.reserve()
        assertNotNull(reservation)
        val callbackEntered = CountDownLatch(1)
        val otherThreadDone = CountDownLatch(1)
        val otherThreadFinishedInsideCallback = AtomicBoolean(false)
        val toldWhileOtherThreadWaited = AtomicBoolean(false)

        admission.whenDrained {
            callbackEntered.countDown()
            toldWhileOtherThreadWaited.set(otherThreadDone.await(10, TimeUnit.SECONDS))
        }
        val helper = thread(name = "admission-probe") {
            if (callbackEntered.await(10, TimeUnit.SECONDS)) {
                // Touching the admission from another thread while the telling
                // runs: only possible when the telling holds no lock.
                assertNull(admission.reserve(), "the admission is closing inside the telling")
                assertFalse(admission.hasPendingStartup(), "the telling thread already gave it back")
                otherThreadFinishedInsideCallback.set(true)
            }
            otherThreadDone.countDown()
        }

        admission.beginClosing()
        reservation!!.release()
        helper.join(10_000)

        assertFalse(helper.isAlive, "the helper thread ended")
        assertTrue(otherThreadFinishedInsideCallback.get(), "the helper touched the admission")
        assertTrue(
            toldWhileOtherThreadWaited.get(),
            "the telling waited for another thread to use the admission: no lock was held",
        )
    }

    @Test
    fun `the launch gate revokes a start that arrives after the closing began`() {
        val reservation = admission.reserve()
        assertNotNull(reservation)
        val registered = AtomicBoolean(false)
        val started = AtomicBoolean(false)

        admission.beginClosing()
        val gate = admission.tryStartChild(
            register = { registered.set(true) },
            unregister = { registered.set(false) },
            start = { started.set(true) },
        )

        assertEquals(AdmissionLifecycle.ChildStart.RevokedByClosing, gate, "the gate revoked the start")
        assertFalse(registered.get(), "nothing was registered behind the closing")
        assertFalse(started.get(), "no thread was started behind the closing")
    }

    @Test
    fun `the launch gate registers then starts while open and undoes on failure`() {
        val order = mutableListOf<String>()
        val started = admission.tryStartChild(
            register = { order.add("register") },
            unregister = { order.add("unregister") },
            start = { order.add("start") },
        )

        assertEquals(AdmissionLifecycle.ChildStart.Started, started, "the gate admitted the child")
        assertEquals(listOf("register", "start"), order, "registration comes before the start")

        val failure = IllegalStateException("cannot start")
        val failed = admission.tryStartChild(
            register = { order.add("register") },
            unregister = { order.add("unregister") },
            start = { throw failure },
        )

        assertEquals(
            AdmissionLifecycle.ChildStart.Failed(failure),
            failed,
            "the failure that starting raised travels with the answer",
        )
        assertEquals(
            listOf("register", "start", "register", "unregister"),
            order,
            "a failed start undoes its registration",
        )
    }

    @Test
    fun `waiting for the reservations drains when the last one is given back`() {
        val reservation = admission.reserve()
        assertNotNull(reservation)
        val waiting = CountDownLatch(1)
        val outcome = AtomicReference<AdmissionLifecycle.ReservationDrain?>()
        val waiter = thread(name = "admission-waiter") {
            outcome.set(
                admission.awaitReservationsDrained(deadlineMillis = 60_000L) {
                    waiting.countDown()
                    60_000L
                },
            )
        }

        assertTrue(waiting.await(10, TimeUnit.SECONDS), "the waiter reached its wait")
        reservation!!.release()
        waiter.join(10_000)

        assertFalse(waiter.isAlive, "the waiter ended when the reservation drained")
        assertEquals(
            AdmissionLifecycle.ReservationDrain.Drained,
            outcome.get(),
            "the wait drained instead of timing out",
        )
        assertEquals(0, admission.pendingStartupCount(), "no reservation is left counted")
    }

    @Test
    fun `waiting for the reservations reports the deadline without dropping them`() {
        val reservation = admission.reserve()
        assertNotNull(reservation)

        val outcome = admission.awaitReservationsDrained(deadlineMillis = 0L) { 0L }

        assertEquals(
            AdmissionLifecycle.ReservationDrain.DeadlineExceeded,
            outcome,
            "a spent budget is told as the deadline",
        )
        assertEquals(1, admission.pendingStartupCount(), "the reservation is still counted, not dropped")
        reservation!!.release()
        assertEquals(0, admission.pendingStartupCount(), "the reservation still gives back afterwards")
    }

    @Test
    fun `waiting for the reservations reports an interruption apart from the deadline`() {
        val reservation = admission.reserve()
        assertNotNull(reservation)
        val waiting = CountDownLatch(1)
        val outcome = AtomicReference<AdmissionLifecycle.ReservationDrain?>()
        val waiter = thread(name = "admission-waiter") {
            outcome.set(
                admission.awaitReservationsDrained(deadlineMillis = 60_000L) {
                    waiting.countDown()
                    60_000L
                },
            )
        }

        assertTrue(waiting.await(10, TimeUnit.SECONDS), "the waiter reached its wait")
        waiter.interrupt()
        waiter.join(10_000)

        assertFalse(waiter.isAlive, "the waiter ended when it was interrupted")
        assertEquals(
            AdmissionLifecycle.ReservationDrain.Interrupted,
            outcome.get(),
            "an interruption is told apart from the deadline",
        )
        assertEquals(1, admission.pendingStartupCount(), "the reservation is still counted")
        reservation!!.release()
    }
}
