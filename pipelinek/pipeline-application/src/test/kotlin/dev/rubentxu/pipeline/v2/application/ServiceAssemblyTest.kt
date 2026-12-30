package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.events.durable.SqliteEventStore
import dev.rubentxu.pipeline.v2.service.ServiceProtocol
import dev.rubentxu.pipeline.v2.service.ServiceRequest
import dev.rubentxu.pipeline.v2.service.ServiceResponse
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The assembly of the service: a valid policy and the opened ports become
 * the supervisor and the operations.
 *
 * ## The guarantee under trial
 *
 * The supervisor is composed once and the SAME supervisor answers behind
 * the health operations: the health carries the cleanup diagnosis fields
 * only because its supplier is that supervisor. And a port that cannot be
 * opened by the assembly is a refusal value the caller can refuse by name,
 * never an exception that flies past the caller holding the open store.
 *
 * ## The capacity this serves
 *
 * The verb composes the service over what the policy read, and the
 * operator learns by name when the material cannot be composed instead of
 * the process dying with a stack trace over an open substrate.
 *
 * ## Why this instrument
 *
 * The cheapest instrument that can fail is the assembly itself over a
 * temporary directory: the real store and the real supervisor port are
 * composed for the happy row, and the error row points the control root
 * at a regular file, which no durable opening can use as a directory.
 */
class ServiceAssemblyTest {

    @Test
    fun `a valid policy and the opened ports compose the supervisor and the health operations`(
        @TempDir root: Path,
    ) {
        val control = Files.createDirectories(root.resolve("control"))
        val store = SqliteEventStore(root.resolve("events.db").toString())
        val supervisor = ServiceAssembly.supervisor(
            policy = policy(root),
            dbAbsolute = root.resolve("events.db"),
            controlAbsolute = control,
            supervisionRoot = root.resolve("supervisions"),
            clock = SystemClock(),
            collaborators = ServiceCollaborators(),
        )
        try {
            val composed = assertInstanceOf(
                ServiceComposition.Composed::class.java,
                ServiceAssembly.service(
                    store = store,
                    substrate = substrate(root, control),
                    clock = SystemClock(),
                    supervisor = supervisor,
                    cancellations = null,
                    answers = answers(),
                ),
                "the real ports compose operations and streets over the opened store",
            )

            val health = assertInstanceOf(
                ServiceResponse.Answered::class.java,
                composed.operations.answer(ServiceRequest.Health(ServiceProtocol.SCHEMA)),
            )
            assertTrue(
                health.result.containsKey("cleanupFailures"),
                "the health asks the one composed supervisor for its cleanup diagnosis: ${health.result}",
            )
            assertTrue(
                health.result.containsKey("cleanupFailuresDiscarded"),
                "and how many diagnoses that supervisor's retention discarded: ${health.result}",
            )
        } finally {
            supervisor.close()
            store.close()
        }
    }

    @Test
    fun `a port the assembly cannot open is a refusal value and not an exception`(@TempDir root: Path) {
        // The control root is a regular file: no opening below it can use
        // it as the directory the durable material lives in.
        val controlAsFile = Files.writeString(root.resolve("control"), "not a directory")
        val store = SqliteEventStore(root.resolve("events.db").toString())
        val supervisor = ServiceAssembly.supervisor(
            policy = policy(root),
            dbAbsolute = root.resolve("events.db"),
            controlAbsolute = controlAsFile,
            supervisionRoot = root.resolve("supervisions"),
            clock = SystemClock(),
            collaborators = ServiceCollaborators(),
        )
        try {
            val refused = assertInstanceOf(
                ServiceComposition.Refused::class.java,
                ServiceAssembly.service(
                    store = store,
                    substrate = substrate(root, controlAsFile),
                    clock = SystemClock(),
                    supervisor = supervisor,
                    cancellations = null,
                    answers = answers(),
                ),
                "the failure is translated beside the effect that failed",
            )
            assertTrue(refused.detail.isNotBlank(), "the refusal says what could not be composed")
        } finally {
            supervisor.close()
            store.close()
        }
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

    /** The answer sources of a service that grants no input answer and no session. */
    private fun answers(): ServiceAnswerSources = ServiceAnswerSources(
        providers = ConfigurationProviderSessions(),
        inputs = null,
        credentialSessions = null,
        parameterDescriptions = ApprovedManifestDescriber(ServiceStartAdmission(null, null)),
    )
}
