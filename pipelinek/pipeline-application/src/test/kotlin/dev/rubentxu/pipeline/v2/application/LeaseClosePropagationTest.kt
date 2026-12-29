package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * A lease whose close fails, through the real preparation adapter into the ownership: the
 * failure reaches it, is diagnosed exactly once by kind, and the first cause still settles.
 */
class LeaseClosePropagationTest {

    @Test
    fun `preparation lets a failing lease close reach its caller`(@TempDir root: Path) {
        val attempts = AtomicInteger(0)
        val adapter = preparation(root)
        assertThrows(IllegalStateException::class.java) {
            adapter.closeLease(FailingLease(root, attempts))
        }
        assertEquals(1, attempts.get(), "the close was attempted once")
        adapter.closeLease(null)
    }

    @Test
    fun `a failing lease close is diagnosed exactly once and the first cause survives`(@TempDir root: Path) {
        val settled = Settled(root)
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")
        assertTrue(settled.ownership.failBeforeTransfer(refusal), "the launch closes")
        assertEquals(
            listOf(CleanupFailure("close-lease", "IllegalStateException")), settled.diagnoses.toList(),
            "the close that did not land is diagnosed once, by kind and never by message",
        )
        assertFalse(settled.diagnoses.single().toString().contains("sensitive-value"),
            "nor does what the message named travel into the diagnosis")
        assertEquals(1, settled.attempts.get(), "the close was attempted once")
        assertEquals(1, settled.slots.get(), "the slot went back")
        assertEquals(listOf("key-1" to refusal), settled.claims.toList(), "the claim carries the first cause")
        settled.ownership.closeLeaseOnce()
        assertFalse(
            settled.ownership.failBeforeTransfer(ServiceRefusal.RunStartRefused("late", "late")),
            "a closed launch does not close again",
        )
        assertEquals(1, settled.diagnoses.size, "and no second close is diagnosed")
        assertEquals(1, settled.attempts.get(), "without a second attempt")
        assertEquals(1, settled.slots.get(), "or a second slot return")
    }

    @Test
    fun `the first cause and the slot survive a failing observer over the real adapter`(@TempDir root: Path) {
        val settled = Settled(root, observerFails = true)
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")
        assertTrue(settled.ownership.failBeforeTransfer(refusal), "the launch closes")
        settled.ownership.closeLeaseOnce()
        assertEquals(1, settled.observerAttempts.get(), "the observer was told once, and not retried")
        assertEquals(1, settled.attempts.get(), "the close was attempted once")
        assertEquals(1, settled.slots.get(), "the slot went back even though the observer failed")
        assertEquals(listOf("key-1" to refusal), settled.claims.toList(), "the claim carries the first cause")
    }

    /** The real preparation, with inert collaborators: closing a lease touches none of them. */
    private fun preparation(root: Path): ServiceStartPreparation {
        val registry = assertInstanceOf(
            ServiceStartRegistryReading.Read::class.java,
            ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME)),
        ).registry
        return ServiceStartPreparation(
            admission = ServiceStartAdmission(null, null), registry = registry,
            collaborators = ServiceCollaborators(),
            command = ServiceRunCommand("/usr/bin/java", "/tmp/classpath", "MainKt"),
            runPolicy = ServiceRunPolicy("/tmp/store.db", "/tmp/control", 60_000L, false),
            limits = ServiceStartLimits(), supervisionRoot = root,
            trainingArchiveFor = { null },
        )
    }

    /** A lease double whose close always fails, counting its attempts. */
    private class FailingLease(directory: Path, private val attempts: AtomicInteger) :
        RunBrokerLease(directory, null, null, null, null, true, false) {
        override fun close() {
            attempts.incrementAndGet()
            throw IllegalStateException("token=sensitive-value at /private/path")
        }
    }

    /** An ownership wired as the supervisor wires it, over the real adapter and a failing lease. */
    private inner class Settled(root: Path, observerFails: Boolean = false) {
        val diagnoses = Collections.synchronizedList(mutableListOf<CleanupFailure>())
        val claims = Collections.synchronizedList(mutableListOf<Pair<String, ServiceRefusal>>())
        val slots = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val observerAttempts = AtomicInteger(0)
        private val adapter = preparation(root)
        val ownership = LaunchOwnership(
            key = "key-1", failClaimOf = { k, r -> claims += k to r },
            completeClaimOf = { _, _ -> }, releaseSlotOf = { slots.incrementAndGet() },
            closeLeaseOf = { lease -> adapter.closeLease(lease) },
            onCleanupFailure = { failure ->
                observerAttempts.incrementAndGet()
                if (observerFails) throw IllegalStateException("the observer is down")
                diagnoses += failure
            },
        ).also { it.attachLease(FailingLease(root, attempts)) }
    }
}
