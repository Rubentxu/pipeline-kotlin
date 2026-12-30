package dev.rubentxu.pipeline.v2.application

import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The stop of a service: one shared deadline for every child and every reservation.
 *
 * ## The guarantee under trial
 *
 * That a stop computed against a spent budget joins nobody, interrupts every survivor and
 * tells each one apart from the caller's own interruption; that reservations still in flight
 * share the same deadline, are told with the stop's own cause and are kept counted, never
 * dropped; and that a stop with nothing alive drains at once and tells the drain exactly
 * once. The supervisor's own rows walk the same facts through the facade: these rows read
 * the result the coordinator answers with, where the facade answers only that it stopped.
 *
 * ## Why a controlled clock and barriers, not sleeps
 *
 * The budget is spent by the reading, not by waiting: a clock whose first reading starts the
 * budget and whose later readings jump past its deadline spends seconds of budget without
 * spending a millisecond of wall time. The interruption row parks the stopping thread in its
 * join on a barrier and interrupts it there, so the ordering is named instead of hoped for.
 * Every wait is bounded, so a broken ordering fails the row instead of hanging it.
 */
class ShutdownCoordinatorTest {

    /** The diagnoses told to the coordinator under trial, in the order they were told. */
    private val records = CopyOnWriteArrayList<CleanupFailure>()

    @Test
    fun `a spent budget joins nobody, cancels the jobs and interrupts every survivor as a deadline`() {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(2)
        val threads = List(2) { index -> blockedThread(release, interrupted, "coordinator-blocked-$index") }
        val jobs = List(2) { Job() }
        val readings = AtomicInteger(0)
        val coordinator = coordinator(
            admission = AdmissionLifecycle(hasLiveChildren = { threads.any { it.isAlive } }),
            jobs = jobs,
            threads = threads,
            waitMillis = 5_000L,
            monotonic = { if (readings.incrementAndGet() == 1) 0L else 1_000_000L },
        )

        try {
            val result = coordinator.shutdown()

            assertEquals(
                ShutdownCoordinator.DrainResult(interrupted = false, survivingThreads = 2, pendingReservations = 0),
                result,
                "a spent budget leaves every child standing, told as the deadline and not as an interruption",
            )
            assertTrue(jobs.all { it.isCancelled }, "every living job was cancelled before the joins")
            assertEquals(
                List(2) { CleanupFailure("shutdown-wait", "ShutdownDeadlineExceeded") },
                records.toList(),
                "each survivor was interrupted and told once, by the step that waited for it",
            )
            assertTrue(
                interrupted.await(10, TimeUnit.SECONDS),
                "every survivor was actually interrupted, not only told",
            )
            assertTrue(threads.all { it.isAlive }, "no survivor was dropped: each child is still there to be asked about")
        } finally {
            release.countDown()
            threads.forEach { it.join(10_000) }
        }
    }

    @Test
    fun `a reservation in flight shares the spent budget, is told and stays counted`() {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val child = blockedThread(release, interrupted, "coordinator-blocked-pending")
        val admission = AdmissionLifecycle(hasLiveChildren = { child.isAlive })
        val reservation = admission.reserve()
        assertNotNull(reservation, "the admission is open before the stop")
        val readings = AtomicInteger(0)
        val coordinator = coordinator(
            admission = admission,
            jobs = listOf(Job()),
            threads = listOf(child),
            waitMillis = 5_000L,
            monotonic = { if (readings.incrementAndGet() == 1) 0L else 1_000_000L },
        )

        try {
            val result = coordinator.shutdown()

            assertEquals(
                ShutdownCoordinator.DrainResult(interrupted = false, survivingThreads = 1, pendingReservations = 1),
                result,
                "the survivor and the reservation outlived the same spent budget",
            )
            assertEquals(
                listOf(
                    CleanupFailure("shutdown-wait", "ShutdownDeadlineExceeded"),
                    CleanupFailure("shutdown-wait", "ShutdownDeadlineExceeded"),
                ),
                records.toList(),
                "the survivor was told first and the reservation behind it, both as the deadline",
            )
            assertNull(admission.reserve(), "the admission stopped before the joins: no new reservation is taken")
            assertEquals(1, admission.pendingStartupCount(), "the reservation the deadline left behind stays counted, not dropped")
        } finally {
            release.countDown()
            child.join(10_000)
            reservation!!.release()
        }
        assertEquals(0, admission.pendingStartupCount(), "the kept reservation still gives back afterwards")
    }

    @Test
    fun `an interrupted stop tells its own cause apart from the deadline and restores the status`() {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val child = blockedThread(release, interrupted, "coordinator-blocked-interrupted")
        val coordinator = coordinator(
            admission = AdmissionLifecycle(hasLiveChildren = { child.isAlive }),
            jobs = listOf(Job()),
            threads = listOf(child),
            waitMillis = 30_000L,
            monotonic = { System.nanoTime() / 1_000_000L },
        )
        val result = AtomicReference<ShutdownCoordinator.DrainResult?>()
        val statusRestored = AtomicBoolean(false)
        val stopper = thread(name = "coordinator-stopper") {
            result.set(coordinator.shutdown())
            statusRestored.set(Thread.currentThread().isInterrupted)
        }

        try {
            awaitParked(stopper)
            stopper.interrupt()
            stopper.join(10_000)

            assertFalse(stopper.isAlive, "the interrupted stop returned instead of hanging in its join")
            assertEquals(
                ShutdownCoordinator.DrainResult(interrupted = true, survivingThreads = 1, pendingReservations = 0),
                result.get(),
                "the stop's own interruption is its cause, apart from any deadline",
            )
            assertTrue(statusRestored.get(), "the caller reads its own interruption in its status")
            assertEquals(
                listOf(CleanupFailure("shutdown-wait", "InterruptedException")),
                records.toList(),
                "the survivor of an interrupted stop is told as the interruption, never as the deadline",
            )
            assertTrue(
                interrupted.await(10, TimeUnit.SECONDS),
                "the survivor was interrupted when the stop was abandoned",
            )
        } finally {
            release.countDown()
            child.join(10_000)
        }
    }

    @Test
    fun `a stop with nothing alive drains at once and tells the drain exactly once`() {
        val admission = AdmissionLifecycle(hasLiveChildren = { false })
        val drained = AtomicInteger(0)
        admission.whenDrained { drained.incrementAndGet() }
        val coordinator = coordinator(
            admission = admission,
            jobs = emptyList(),
            threads = emptyList(),
            waitMillis = 2_000L,
            monotonic = { System.nanoTime() / 1_000_000L },
        )

        assertEquals(
            ShutdownCoordinator.DrainResult(interrupted = false, survivingThreads = 0, pendingReservations = 0),
            coordinator.shutdown(),
            "nothing alive and nothing pending is a drained stop",
        )
        assertEquals(1, drained.get(), "the drain was told by the stop that found nothing left")
        assertTrue(records.isEmpty(), "a drained stop tells no shutdown failure")

        assertEquals(
            ShutdownCoordinator.DrainResult(interrupted = false, survivingThreads = 0, pendingReservations = 0),
            coordinator.shutdown(),
            "a second stop over a drained admission drains again without new facts",
        )
        assertEquals(1, drained.get(), "the drain is not told twice")
    }

    /** The coordinator under trial, asked for the [jobs] and [threads] each row hands it. */
    private fun coordinator(
        admission: AdmissionLifecycle,
        jobs: List<Job>,
        threads: List<Thread>,
        waitMillis: Long,
        monotonic: () -> Long,
    ): ShutdownCoordinator = ShutdownCoordinator(
        shutdownWaitMillis = waitMillis,
        monotonicMillis = monotonic,
        recordCleanupFailure = { failure -> records.add(failure) },
        admissionLifecycle = admission,
        liveJobsSnapshot = { jobs },
        liveThreadsSnapshot = { threads },
    )

    /**
     * A child thread that blocks until [release] opens and ignores every interruption, each
     * refusal of one signalled on [interrupted]: a child that outlives every budget it is
     * given until the row lets it end.
     */
    private fun blockedThread(release: CountDownLatch, interrupted: CountDownLatch, name: String): Thread =
        thread(name = name, isDaemon = true) {
            var released = false
            while (!released) {
                try {
                    release.await()
                    released = true
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
            }
        }

    /** Waits until [candidate] is parked in its wait, bounded so a row fails instead of hanging. */
    private fun awaitParked(candidate: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (candidate.state != Thread.State.TIMED_WAITING && candidate.state != Thread.State.WAITING) {
            assertTrue(
                candidate.isAlive && System.nanoTime() < deadline,
                "the stopping thread parked in its join: ${candidate.state}",
            )
            Thread.sleep(5)
        }
    }
}
