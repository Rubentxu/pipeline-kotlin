package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.events.durable.EventStoreAdmission
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.admitEventStore
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

/**
 * The opening of the service: the substrate and the bindings become the
 * composed service, or the refusal that says why it does not start.
 *
 * ## The guarantee under trial
 *
 * The sweep of the leftovers of an earlier process runs only once this
 * process holds its socket, and a failure to bind closes what the opening
 * opened —the store and the credential provider— and sweeps nothing: a
 * second service on the same directory fails to bind, and it must not remove
 * the brokers of the runs of the service that is alive.
 *
 * ## The capacity this serves
 *
 * An operator who starts a second service over a socket already served
 * learns that it cannot start, and the runs of the first service keep their
 * brokers. A refusal that left the store open would hold the operator's file
 * in a process that serves nothing.
 *
 * ## Why this instrument
 *
 * The opening is composed over a temporary substrate with a recording
 * credential provider: the happy row reads the sweep and the closing in the
 * filesystem and in the provider, and the failure row holds the socket with
 * a barrier transport, so the bind fails at the exact step the guarantee is
 * about.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class ServiceOpeningsTest {

    @Test
    fun `the substrate and the bindings compose the service and sweep once the socket is held`(
        @TempDir root: Path,
    ) {
        val control = Files.createDirectories(root.resolve("control"))
        createStore(root)
        val leftover = plantLeftover(root)
        val provider = ProviderDouble()
        val errors = ByteArrayOutputStream()

        val composed = assertInstanceOf(
            ServeComposition.Composed::class.java,
            ServiceOpenings.compose(
                substrate = substrate(root, control),
                policy = policy(root),
                authorizations = authorizations(),
                clock = SystemClock(),
                err = PrintStream(errors, true),
                openings = openings(provider),
            ),
            "the real substrate composes over the bindings: $errors",
        )

        assertTrue(
            Files.exists(root.resolve("service.sock")),
            "the composed service holds its socket",
        )
        assertFalse(
            Files.exists(leftover),
            "the leftovers of an earlier process were swept once the socket was held",
        )
        assertFalse(
            provider.closed.get(),
            "the credential provider the opening opened is handed over, not closed",
        )

        composed.close()

        assertTrue(
            provider.closed.get(),
            "the single owner of the closing gives the credential provider back",
        )
        assertFalse(
            Files.exists(root.resolve("service.sock")),
            "the closing gives the socket back",
        )
    }

    @Test
    fun `without the socket there is no sweep and the bind failure closes what the opening opened`(
        @TempDir root: Path,
    ) {
        val control = Files.createDirectories(root.resolve("control"))
        createStore(root)
        val leftover = plantLeftover(root)
        val provider = ProviderDouble()
        val errors = ByteArrayOutputStream()
        // The barrier: another process holds the socket, so this opening
        // cannot bind it and must refuse without touching its brokers.
        val blocker = UnixSocketTransport.bind(root.resolve("service.sock"))
        try {
            val refused = assertInstanceOf(
                ServeComposition.Refused::class.java,
                ServiceOpenings.compose(
                    substrate = substrate(root, control),
                    policy = policy(root),
                    authorizations = authorizations(),
                    clock = SystemClock(),
                    err = PrintStream(errors, true),
                    openings = openings(provider),
                ),
                "a socket held by another service is a refusal, not a start: $errors",
            )
            assertTrue(
                provider.closed.get(),
                "the bind failure closes the credential provider the opening opened",
            )
            assertTrue(
                Files.exists(leftover),
                "without the socket there is no sweep: the brokers of the live service stay",
            )
            assertTrue(
                errors.toString().isNotBlank(),
                "the refusal says why the service does not start: ${refused.exit}",
            )
        } finally {
            blocker.close()
        }
    }

    /** Creates the store the operator named, with the producer's schema, and gives it back. */
    private fun createStore(root: Path) {
        val admitted = admitEventStore(root.resolve("events.db").toString(), EventStorePurpose.Produce)
        val store = assertInstanceOf(EventStoreAdmission.Admitted::class.java, admitted).store
        store.close()
    }

    /** One leftover of an earlier process below the brokers root of [root]. */
    private fun plantLeftover(root: Path): Path {
        val leftover = root.resolve(BROKERS_DIRECTORY).resolve("stale-run").resolve("leftover.txt")
        Files.createDirectories(leftover.parent)
        Files.writeString(leftover, "of an earlier process")
        return leftover
    }

    /** A declaration that starts no run, as a service without scripts is composed. */
    private fun policy(root: Path): ServiceRunDeclaration {
        val reading = assertInstanceOf(
            ServiceStartRegistryReading.Read::class.java,
            ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME)),
        )
        return ServiceRunDeclaration(
            scriptsRoot = null,
            workspacesRoot = null,
            deadlineMillis = 60_000L,
            startDeadlineMillis = 30_000L,
            maxSupervisedRuns = 4,
            allowNetwork = false,
            registry = reading.registry,
        )
    }

    /** The substrate above [root], with its control root at [control]. */
    private fun substrate(root: Path, control: Path): ServeSubstrate = ServeSubstrate(
        dbPath = root.resolve("events.db").toString(),
        dbAbsolute = root.resolve("events.db"),
        controlRoot = control.toString(),
        controlAbsolute = control,
        controlRootPath = control,
        socketAbsolute = root.resolve("service.sock"),
        socketPath = root.resolve("service.sock").toString(),
    )

    /** One authorization that grants a credential and no right to cancel or answer. */
    private fun authorizations(): ServiceAuthorizations = ServiceAuthorizations.of(
        listOf(
            ServiceAuthorization(
                TOKEN,
                "operator",
                ServiceScope.All,
                setOf(CredentialGrant("deploy-key", BrokeredCredentialKind.STRING)),
            ),
        ),
    )

    /** The openings that hand [provider] over as the credential store of the service. */
    private fun openings(provider: ProviderDouble): ServeOpenings = ServeOpenings(
        environment = emptyMap(),
        brokerOpening = { ServiceCredentialAccess.Opened(provider) },
        telemetryOpening = { NoopPipelineTelemetry },
    )

    /** A provider that records whether it was closed and is never asked for a credential. */
    private class ProviderDouble : CredentialProvider {
        val closed = AtomicBoolean(false)

        override val providerId: String = "provider-double"

        override fun resolve(id: CredentialsId): SecretHandle = error("not asked in these rows")

        override fun resolveToCredential(id: CredentialsId): Credential = error("not asked in these rows")

        override fun close() {
            closed.set(true)
        }
    }

    private companion object {
        const val TOKEN: String = "token-1"
    }
}
