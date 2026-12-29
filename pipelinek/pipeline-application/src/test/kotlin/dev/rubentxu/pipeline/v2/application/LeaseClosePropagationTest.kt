package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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

    @Test
    fun `simultaneous inner failures are each attempted once and told apart in order`(@TempDir root: Path) {
        val brokerFailure = IllegalStateException("token=sensitive-value at /private/path")
        val toolFailure = IllegalStateException("tool secret")
        val providerFailure = IllegalArgumentException("provider secret")
        val toolPortFailure = IllegalStateException("port secret")
        val brokerAttempts = AtomicInteger(0)
        val toolAttempts = AtomicInteger(0)
        val providerAttempts = AtomicInteger(0)
        val toolPortAttempts = AtomicInteger(0)
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        val lease = RunBrokerLease(
            directory = directory,
            broker = FailingCredentialBroker(brokerAttempts, brokerFailure),
            toolBroker = FailingToolBroker(toolAttempts, toolFailure),
            owned = FailingProvider(providerAttempts, providerFailure),
            ownedToolPort = FailingToolPort(toolPortAttempts, toolPortFailure),
            servesCredentials = true,
            servesTools = true,
        )
        val settled = Settled(root, leaseOf = { lease })
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")
        assertTrue(settled.ownership.failBeforeTransfer(refusal), "the launch closes")
        assertEquals(
            listOf(
                CleanupFailure("close-lease:broker", "IllegalStateException"),
                CleanupFailure("close-lease:tools", "IllegalStateException"),
                CleanupFailure("close-lease:provider", "IllegalArgumentException"),
                CleanupFailure("close-lease:tool-port", "IllegalStateException"),
            ),
            settled.diagnoses.toList(),
            "each inner step that failed is diagnosed by its own name, in closing order",
        )
        assertFalse(
            settled.diagnoses.toString().contains("sensitive-value") ||
                settled.diagnoses.toString().contains("secret") ||
                settled.diagnoses.toString().contains("/private/path"),
            "no message of an inner failure travels into a diagnosis",
        )
        assertEquals(1, brokerAttempts.get(), "the credential broker was attempted once")
        assertEquals(1, toolAttempts.get(), "the tool broker was attempted once")
        assertEquals(1, providerAttempts.get(), "the provider was attempted once")
        assertEquals(1, toolPortAttempts.get(), "the tool port was attempted once")
        assertFalse(Files.exists(directory), "the directory still went away behind the failures")
        assertEquals(1, settled.slots.get(), "the slot went back")
        assertEquals(listOf("key-1" to refusal), settled.claims.toList(), "the claim carries the first cause")
    }

    @Test
    fun `the first inner failure is the cause and the rest travel suppressed`(@TempDir root: Path) {
        val brokerFailure = IllegalStateException("broker down")
        val providerFailure = IllegalArgumentException("provider down")
        val toolPortFailure = IllegalStateException("port down")
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        val lease = RunBrokerLease(
            directory = directory,
            broker = FailingCredentialBroker(AtomicInteger(0), brokerFailure),
            toolBroker = null,
            owned = FailingProvider(AtomicInteger(0), providerFailure),
            ownedToolPort = FailingToolPort(AtomicInteger(0), toolPortFailure),
            servesCredentials = true,
            servesTools = false,
        )
        val failure = assertThrows(RunBrokerCloseException::class.java) { lease.close() }
        assertEquals(
            listOf("broker", "provider", "tool-port"), failure.failures.map { it.step },
            "the failures name the steps that failed",
        )
        assertSame(brokerFailure, failure.cause, "the first failure met is the cause")
        assertEquals(
            listOf(providerFailure, toolPortFailure), failure.suppressed.toList(),
            "the later failures are kept behind it, not masked by it",
        )
        assertEquals(
            listOf(brokerFailure, providerFailure, toolPortFailure), failure.failures.map { it.cause },
            "each incidence carries its own cause with its phase",
        )
        assertEquals(
            listOf("IllegalStateException", "IllegalArgumentException", "IllegalStateException"),
            failure.failures.map { it.kind },
            "and names its kind without repeating what the failure said",
        )
        lease.close()
    }

    @Test
    fun `a provider that fails alone reaches the diagnosis instead of staying silent`(@TempDir root: Path) {
        val providerAttempts = AtomicInteger(0)
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        val lease = RunBrokerLease(
            directory = directory,
            broker = null,
            toolBroker = null,
            owned = FailingProvider(providerAttempts, IllegalStateException("token=sensitive-value")),
            ownedToolPort = null,
            servesCredentials = true,
            servesTools = false,
        )
        val settled = Settled(root, leaseOf = { lease })
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")
        assertTrue(settled.ownership.failBeforeTransfer(refusal), "the launch closes")
        assertEquals(
            listOf(CleanupFailure("close-lease:provider", "IllegalStateException")),
            settled.diagnoses.toList(),
            "the provider that would not close is diagnosed by its step",
        )
        assertFalse(
            settled.diagnoses.single().toString().contains("sensitive-value"),
            "nor does what its message named travel into the diagnosis",
        )
        assertEquals(1, providerAttempts.get(), "the provider was attempted once")
        assertFalse(Files.exists(directory), "the directory went away")
    }

    @Test
    fun `a directory that cannot be removed is told apart and the next sweep retries it`(@TempDir root: Path) {
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        Files.writeString(directory.resolve("broker.sock"), "leftover")
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
        val lease = RunBrokerLease(directory, null, null, null, null, true, false)
        try {
            val failure = assertThrows(RunBrokerCloseException::class.java) { lease.close() }
            assertEquals(
                listOf(RunBrokerLease.STEP_DIRECTORY), failure.failures.map { it.step },
                "the directory that stayed is its own step failure",
            )
            assertTrue(Files.exists(directory), "what could not be removed stays behind")
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        }
        RunBrokerLease.sweep(root)
        assertFalse(Files.exists(directory), "the sweep of the next start removes what the closing left")
    }

    @Test
    fun `a clean lease closes without a failure and a second close is a no-op`(@TempDir root: Path) {
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        val lease = RunBrokerLease(directory, null, null, null, null, true, false)
        lease.close()
        assertFalse(Files.exists(directory), "the directory went away")
        lease.close()
    }

    @Test
    fun `the distinguished steps land in the bounded retention the health reads`(@TempDir root: Path) {
        val log = CleanupFailureLog(capacity = 8, sink = {})
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        val lease = RunBrokerLease(
            directory = directory,
            broker = FailingCredentialBroker(AtomicInteger(0), IllegalStateException("broker down")),
            toolBroker = null,
            owned = FailingProvider(AtomicInteger(0), IllegalArgumentException("provider down")),
            ownedToolPort = null,
            servesCredentials = true,
            servesTools = false,
        )
        val settled = Settled(root, leaseOf = { lease }, failureSink = { failure -> log.record(failure) })
        val refusal = ServiceRefusal.RunStartRefused("first-cause", "the broker store is down")
        assertTrue(settled.ownership.failBeforeTransfer(refusal), "the launch closes")
        val diagnosis = log.snapshot()
        assertEquals(
            listOf(
                CleanupFailure("close-lease:broker", "IllegalStateException"),
                CleanupFailure("close-lease:provider", "IllegalArgumentException"),
            ),
            diagnosis.retained,
            "the snapshot the health carries tells the steps apart",
        )
        assertEquals(0L, diagnosis.discarded, "and nothing was displaced")
    }

    @Test
    fun `a transport that fails to close reaches the lease by its broker step and its own step`(@TempDir root: Path) {
        val directory = Files.createDirectory(root.resolve("lease-dir"))
        val lease = RunBrokerLease(
            directory = directory,
            broker = RunCredentialBroker(
                FailingCloseTransport(IOException("token=sensitive-value at /private/path")),
                "session-token",
                emptySet(),
                null,
            ),
            toolBroker = RunToolBroker(
                FailingCloseTransport(IOException("tool token=sensitive-value at /private/path")),
                "session-token",
                InertToolPort,
            ),
            owned = null,
            ownedToolPort = null,
            servesCredentials = true,
            servesTools = true,
        )
        val failure = assertThrows(RunBrokerCloseException::class.java) { lease.close() }
        assertEquals(listOf("broker", "tools"), failure.failures.map { it.step }, "each broker is its own lease step")
        assertEquals(
            listOf(listOf("transport"), listOf("transport")),
            failure.failures.map { failureOf -> (failureOf.cause as BrokerCloseException).failures.map { it.step } },
            "and each broker names the transport step that failed inside it",
        )
        assertEquals(
            listOf("BrokerCloseException", "BrokerCloseException"), failure.failures.map { it.kind },
            "the lease diagnosis travels by kind",
        )
        assertFalse(
            failure.message!!.contains("sensitive-value") || failure.message!!.contains("/private/path"),
            "nor does what the transport failure said travel into the lease message",
        )
        assertFalse(Files.exists(directory), "the directory still went away behind the broker failures")
        lease.close()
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

    /** A transport that ends at once and fails to close with the failure it was given. */
    private class FailingCloseTransport(private val failure: IOException) : ServiceTransport {
        override fun accept(): ServiceConnection? = null

        override fun close() {
            throw failure
        }
    }

    /** A transport that accepts nothing: a broker double never starts against it. */
    private object InertTransport : ServiceTransport {
        override fun accept(): ServiceConnection? = null
        override fun close() {}
    }

    /** A credential broker double whose close always fails, counting its attempts. */
    private class FailingCredentialBroker(
        private val attempts: AtomicInteger,
        private val failure: RuntimeException,
    ) : RunCredentialBroker(InertTransport, "session-token", emptySet(), null) {
        override fun close() {
            attempts.incrementAndGet()
            throw failure
        }
    }

    /** A tool broker double whose close always fails, counting its attempts. */
    private class FailingToolBroker(
        private val attempts: AtomicInteger,
        private val failure: RuntimeException,
    ) : RunToolBroker(InertTransport, "session-token", InertToolPort) {
        override fun close() {
            attempts.incrementAndGet()
            throw failure
        }
    }

    /** A tool port that is never asked in these rows. */
    private object InertToolPort : ToolBrokerPort {
        override fun acquire(
            requirement: ToolRequirement,
            idempotencyKey: String,
            acquisitionOrdinal: Long,
        ): ToolResolution = error("not asked in these rows")

        override fun release(idempotencyKey: String): Boolean = false
    }

    /** A tool port double whose close always fails, counting its attempts. */
    private class FailingToolPort(
        private val attempts: AtomicInteger,
        private val failure: RuntimeException,
    ) : ToolBrokerPort {
        override fun acquire(
            requirement: ToolRequirement,
            idempotencyKey: String,
            acquisitionOrdinal: Long,
        ): ToolResolution = error("not asked in these rows")

        override fun release(idempotencyKey: String): Boolean = false

        override fun close() {
            attempts.incrementAndGet()
            throw failure
        }
    }

    /** A credential provider double whose close always fails, counting its attempts. */
    private class FailingProvider(
        private val attempts: AtomicInteger,
        private val failure: RuntimeException,
    ) : CredentialProvider {
        override val providerId: String = "failing-provider"

        override fun resolve(id: CredentialsId): SecretHandle = error("not asked in these rows")

        override fun resolveToCredential(id: CredentialsId): Credential = error("not asked in these rows")

        override fun close() {
            attempts.incrementAndGet()
            throw failure
        }
    }

    /** An ownership wired as the supervisor wires it, over the real adapter and a failing lease. */
    private inner class Settled(
        root: Path,
        observerFails: Boolean = false,
        leaseOf: (AtomicInteger) -> RunBrokerLease = { attempts -> FailingLease(root, attempts) },
        failureSink: ((CleanupFailure) -> Unit)? = null,
    ) {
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
                if (failureSink != null) failureSink(failure) else diagnoses += failure
            },
        ).also { it.attachLease(leaseOf(attempts)) }
    }
}
