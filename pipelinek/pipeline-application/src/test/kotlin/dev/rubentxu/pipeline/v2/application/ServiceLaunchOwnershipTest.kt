package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The ownership of one start, raced by the hands that may close it.
 *
 * ## The guarantee under trial
 *
 * That the slot, the broker and the claim of a launch are settled exactly
 * once whoever settles them first —preparation failing, the child thread
 * ending, a refusal racing a timeout— and that the refusal recorded is the
 * first cause, never a cleanup failure dressed as one. A launch the child
 * owns cannot be given back early by a failure that arrives after the
 * transfer.
 *
 * ## Why latches and not sleeps
 *
 * The race is released, not waited for: every contender parks on one latch
 * and is let go together, so the contention is real in every run and the
 * assertions hold for whichever contender wins. A sleep would only make
 * the race likelier on a quiet machine and flakier on a busy one.
 */
class ServiceLaunchOwnershipTest {

    @Test
    fun `racing failures before the transfer settle the launch exactly once with the winner cause`() {
        val settled = Recording()
        val ownership = settled.ownership()
        val contenders = 16
        val ready = CountDownLatch(contenders)
        val go = CountDownLatch(1)
        val winners = Collections.synchronizedList(mutableListOf<ServiceRefusal>())
        val threads = (0 until contenders).map { contender ->
            thread {
                ready.countDown()
                go.await()
                val refusal = ServiceRefusal.RunStartRefused("cause-$contender", "detail-$contender")
                if (ownership.failBeforeTransfer(refusal)) winners += refusal
            }
        }
        ready.await()
        go.countDown()
        threads.forEach { it.join() }

        assertEquals(1, winners.size, "exactly one failure closes the launch")
        assertEquals(1, settled.slotReleases.get(), "the slot went back once")
        assertEquals(1, settled.leaseCloses.get(), "the broker was closed once")
        assertEquals(1, settled.failedClaims.size, "the claim was released once")
        assertEquals(
            winners.single(),
            settled.failedClaims.single().second,
            "the refusal recorded is the first cause, the one that won",
        )
        assertFalse(
            ownership.failBeforeTransfer(ServiceRefusal.RunStartRefused("late", "late")),
            "a closed launch does not close again",
        )
        assertEquals(1, settled.slotReleases.get(), "and the slot did not go back twice")
    }

    @Test
    fun `after the transfer a failure before transfer gives nothing back and the child closing settles once`() {
        val settled = Recording()
        val ownership = settled.ownership()

        assertTrue(ownership.transferToChild(), "the launch moved to the child")
        assertFalse(ownership.transferToChild(), "and it does not move twice")

        val refusal = ServiceRefusal.RunStartRefused("too-late", "too-late")
        assertFalse(
            ownership.failBeforeTransfer(refusal),
            "a launch the child owns is not given back by the caller",
        )
        assertEquals(0, settled.slotReleases.get(), "the slot still belongs to the child")
        assertEquals(0, settled.leaseCloses.get(), "the broker still belongs to the child")
        assertTrue(settled.failedClaims.isEmpty(), "the claim was not failed by the caller")

        ownership.closeLeaseOnce()
        ownership.closeLeaseOnce()
        ownership.releaseSlotOnce()
        ownership.releaseSlotOnce()

        assertEquals(1, settled.leaseCloses.get(), "the broker was closed once, by the child thread")
        assertEquals(1, settled.slotReleases.get(), "the slot went back once, by the child thread")
        assertFalse(
            ownership.failBeforeTransfer(refusal),
            "and a closed launch stays closed",
        )
        assertEquals(1, settled.slotReleases.get(), "without giving the slot back again")
    }

    @Test
    fun `a cleanup failure does not replace the first cause nor skip the rest of the closing`() {
        val settled = Recording(
            closeLeaseThrows = true,
            releaseSlotThrows = true,
        )
        val ownership = settled.ownership()
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")

        assertTrue(
            ownership.failBeforeTransfer(refusal),
            "the launch closes even when its cleanup fails",
        )
        assertEquals(
            listOf("key-1" to refusal),
            settled.failedClaims,
            "the claim still carries the first cause, not a cleanup failure",
        )
        assertEquals(1, settled.leaseCloseAttempts.get(), "the broker close was attempted")
        assertEquals(1, settled.slotReleaseAttempts.get(), "the slot release was attempted")
    }

    @Test
    fun `every absorbed cleanup failure of a closing is diagnosed once, with the first cause preserved`() {
        val settled = Recording(
            closeLeaseThrows = true,
            releaseSlotThrows = true,
            failClaimThrows = true,
        )
        val ownership = settled.ownership()
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")

        assertTrue(
            ownership.failBeforeTransfer(refusal),
            "the launch closes even when every cleanup step fails",
        )
        assertEquals(
            listOf(
                CleanupFailure("close-lease", "IllegalStateException"),
                CleanupFailure("release-slot", "IllegalStateException"),
                CleanupFailure("fail-claim", "IllegalStateException"),
            ),
            settled.cleanupFailures.toList(),
            "each absorbed failure is diagnosed once, by the step that failed, in closing order",
        )
        assertEquals(1, settled.leaseCloseAttempts.get(), "the broker close was attempted once")
        assertEquals(1, settled.slotReleaseAttempts.get(), "the slot release was attempted once")
        assertEquals(1, settled.failClaimAttempts.get(), "the claim release was attempted once")

        assertFalse(
            ownership.failBeforeTransfer(ServiceRefusal.RunStartRefused("late", "late")),
            "a closed launch does not close again",
        )
        assertEquals(
            3,
            settled.cleanupFailures.size,
            "and no step is attempted —or diagnosed— a second time",
        )
        assertEquals(1, settled.slotReleaseAttempts.get(), "without giving the slot back twice")
    }

    @Test
    fun `the child closing diagnoses its absorbed failures once, without a second attempt`() {
        val settled = Recording(
            closeLeaseThrows = true,
            releaseSlotThrows = true,
        )
        val ownership = settled.ownership()
        assertTrue(ownership.transferToChild(), "the launch moved to the child")

        ownership.closeLeaseOnce()
        ownership.closeLeaseOnce()
        ownership.releaseSlotOnce()
        ownership.releaseSlotOnce()

        assertEquals(
            listOf(
                CleanupFailure("close-lease", "IllegalStateException"),
                CleanupFailure("release-slot", "IllegalStateException"),
            ),
            settled.cleanupFailures.toList(),
            "the child closing diagnoses each absorbed failure once",
        )
        assertEquals(1, settled.leaseCloseAttempts.get(), "the broker close was attempted once")
        assertEquals(1, settled.slotReleaseAttempts.get(), "the slot release was attempted once")
    }

    @Test
    fun `a completion failure is operational and is not a cleanup diagnosis`() {
        val settled = Recording(completeThrows = true)
        val ownership = settled.ownership()
        val record = ServiceStartRecord(
            digest = "digest-1",
            runId = "run-1",
            correlationId = "correlation-1",
            ownerId = "owner-1",
            startedAtMs = 1700L,
        )

        assertThrows(IllegalStateException::class.java) {
            ownership.completeClaim(record)
        }
        assertTrue(
            settled.cleanupFailures.isEmpty(),
            "the failure the caller answers is not told as a cleanup failure",
        )
    }

    @Test
    fun `the diagnosis carries the step and the kind, never the message`() {
        val settled = Recording(
            closeLeaseThrows = true,
            failureMessage = "token=sensitive-value at /private/path with process content",
        )
        val ownership = settled.ownership()

        ownership.closeLeaseOnce()

        val failure = settled.cleanupFailures.single()
        assertEquals("close-lease", failure.operation, "the step that failed is named")
        assertEquals("IllegalStateException", failure.kind, "the kind of the failure is named")
        assertFalse(
            failure.toString().contains("sensitive-value"),
            "the message of the failure does not travel into the diagnosis",
        )
        assertFalse(
            failure.toString().contains("/private/path"),
            "nor does what the message named",
        )
    }

    @Test
    fun `a diagnosis sink that fails does not skip the rest of the closing`() {
        val settled = Recording(
            closeLeaseThrows = true,
            releaseSlotThrows = true,
            failClaimThrows = true,
            sinkThrows = true,
        )
        val ownership = settled.ownership()
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")

        assertTrue(
            ownership.failBeforeTransfer(refusal),
            "the launch closes even when the diagnosis cannot be told",
        )
        assertEquals(1, settled.leaseCloseAttempts.get(), "the broker close was attempted")
        assertEquals(1, settled.slotReleaseAttempts.get(), "the slot release was attempted")
        assertEquals(1, settled.failClaimAttempts.get(), "and the claim release was still attempted last")
    }

    @Test
    fun `the claim is settled once between failure and completion`() {
        val settled = Recording()
        val ownership = settled.ownership()
        val refusal = ServiceRefusal.RunStartRefused("no-run", "no run")
        val record = ServiceStartRecord(
            digest = "digest-1",
            runId = "run-1",
            correlationId = "correlation-1",
            ownerId = "owner-1",
            startedAtMs = 1700L,
        )

        assertTrue(ownership.failClaim(refusal), "the first settlement wins")
        assertFalse(ownership.completeClaim(record), "a settled claim is not completed afterwards")
        assertFalse(ownership.failClaim(refusal), "nor failed twice")
        assertEquals(1, settled.failedClaims.size, "the claim was released once")
        assertTrue(settled.completedClaims.isEmpty(), "and never completed")
    }

    @Test
    fun `a completion that fails leaves the claim open to be failed with its cause`() {
        val settled = Recording(completeThrows = true)
        val ownership = settled.ownership()
        val record = ServiceStartRecord(
            digest = "digest-1",
            runId = "run-1",
            correlationId = "correlation-1",
            ownerId = "owner-1",
            startedAtMs = 1700L,
        )

        val failure = assertThrows(IllegalStateException::class.java) {
            ownership.completeClaim(record)
        }
        assertEquals("the record cannot be written", failure.message, "the failure is the caller's to answer")

        val refusal = ServiceRefusal.RunStartRefused("the-launch-could-not-be-recorded", "the record cannot be written")
        assertTrue(
            ownership.failClaim(refusal),
            "the launch is already out, so failing its claim stays possible",
        )
        assertEquals(listOf("key-1" to refusal), settled.failedClaims, "with the cause that failed the recording")
    }

    /**
     * The doors of an ownership, counting what they were asked to settle.
     *
     * The broker itself is a null lease: what this lane settles is the
     * ownership's counting, and the lease's own closing is its own lane's.
     */
    private class Recording(
        private val closeLeaseThrows: Boolean = false,
        private val releaseSlotThrows: Boolean = false,
        private val completeThrows: Boolean = false,
        private val failClaimThrows: Boolean = false,
        private val failureMessage: String = "the cleanup step failed",
        private val sinkThrows: Boolean = false,
    ) {

        /** How many times the slot release was attempted. */
        val slotReleaseAttempts = AtomicInteger(0)

        /** How many times the broker close was attempted. */
        val leaseCloseAttempts = AtomicInteger(0)

        /** The claims released with their refusal. */
        val failedClaims = Collections.synchronizedList(mutableListOf<Pair<String, ServiceRefusal>>())

        /** The claims completed with their record. */
        val completedClaims = Collections.synchronizedList(mutableListOf<Pair<String, ServiceStartRecord>>())

        /** How many times the claim release was attempted. */
        val failClaimAttempts = AtomicInteger(0)

        /** The cleanup failures diagnosed while closing, in absorption order. */
        val cleanupFailures = Collections.synchronizedList(mutableListOf<CleanupFailure>())

        /** How many slot releases landed without failing. */
        val slotReleases = AtomicInteger(0)

        /** How many broker closes landed without failing. */
        val leaseCloses = AtomicInteger(0)

        /** The ownership these doors settle. */
        fun ownership(): LaunchOwnership = LaunchOwnership(
            key = "key-1",
            failClaimOf = { claimKey, refusal ->
                failClaimAttempts.incrementAndGet()
                if (failClaimThrows) throw IllegalStateException(failureMessage)
                failedClaims += claimKey to refusal
            },
            completeClaimOf = { claimKey, record ->
                if (completeThrows) throw IllegalStateException("the record cannot be written")
                completedClaims += claimKey to record
            },
            releaseSlotOf = {
                slotReleaseAttempts.incrementAndGet()
                if (releaseSlotThrows) throw IllegalStateException(failureMessage)
                slotReleases.incrementAndGet()
            },
            closeLeaseOf = {
                leaseCloseAttempts.incrementAndGet()
                if (closeLeaseThrows) throw IllegalStateException(failureMessage)
                leaseCloses.incrementAndGet()
            },
            onCleanupFailure = { failure ->
                if (sinkThrows) throw IllegalStateException("the sink is down")
                cleanupFailures += failure
            },
        )
    }
}
