package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.events.durable.DurableStores
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.ProcessDurableTaskRuntime
import java.nio.file.Files
import java.nio.file.Path

/**
 * The assembly of the service: a valid policy and the ports already opened
 * become the supervisor and the operations the service answers with.
 *
 * The policy arrives READ and decided —this object opens no authorization
 * and no record of the starts, and it binds no socket. The store and the
 * supervisor arrive OPEN and owned by the caller: the caller gives them
 * back when a refusal follows, so the closing keeps a single owner. A
 * failure of a port composed here is a refusal VALUE, returned by the
 * assembly beside the effect that failed, never an exception thrown past
 * the caller that has to close what it opened.
 */
internal object ServiceAssembly {

    /**
     * The supervisor of the runs this service starts.
     *
     * ## Why the paths it hands to the child are ABSOLUTE
     *
     * Because the child works in the directory of its script: a relative path
     * would mean something else there, and the run would write in a place the
     * operator never named.
     *
     * ## Why the record of the starts is NOT a parameter of its own
     *
     * Because the DECLARATION already carries it: a supervisor that received
     * both could be handed one record of the starts and write the promises of
     * another, and the promise of a key is the one thing the record exists to
     * keep.
     */
    fun supervisor(
        policy: ServiceRunDeclaration,
        dbAbsolute: Path,
        controlAbsolute: Path,
        supervisionRoot: Path,
        clock: dev.rubentxu.pipeline.v2.domain.durable.Clock,
        collaborators: ServiceCollaborators,
    ): ServiceRunSupervisor {
        return ServiceRunSupervisor(
            admission = ServiceStartAdmission(policy.scriptsRoot, policy.workspacesRoot),
            runPolicy = ServiceRunPolicy(
                eventStore = dbAbsolute.toString(),
                controlRoot = controlAbsolute.toString(),
                deadlineMillis = policy.deadlineMillis,
                allowNetwork = policy.allowNetwork,
            ),
            command = ServiceCommand(
                javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                classpath = System.getProperty("java.class.path"),
                mainClass = SERVICE_MAIN_CLASS,
                // The archive of the distribution, when the launcher published one:
                // the children map it and read the Kotlin compiler from it instead
                // of from the jar, which is worth more than a second before the
                // run starts.
                sharedArchive = ServiceCommand.sharedArchiveOf(),
            ),
            port = ProcessDurableTaskRuntime(supervisionRoot, clock),
            registry = policy.registry,
            limits = ServiceStartLimits(
                maxSupervisedRuns = policy.maxSupervisedRuns,
                startDeadlineMillis = policy.startDeadlineMillis,
            ),
            supervisionRoot = supervisionRoot,
            collaborators = collaborators,
            // The door that closes a run whose child was killed: it stamps the
            // terminal with the SAME clock the service stamps everything else, so
            // a run that the service closed says when the service closed it.
            closer = EventStoreSupervisedRunCloser(
                dbAbsolute.toString(),
                clock,
                OutputPlaneSupervisedRunOutputSealer(controlAbsolute),
            ),
        )
    }

    /**
     * Composes the operations and the streets of the service over [store].
     *
     * ## Why the two are composed together
     *
     * Because they answer about the SAME substrate: a run that the streets
     * publish and the operations do not know would be a run the service
     * contradicts itself about.
     *
     * ## Why a failure is a value and not an exception
     *
     * Because the caller has to REFUSE it by name and close the store it opened,
     * and a failure that flies out of the composition would skip both.
     */
    fun service(
        store: dev.rubentxu.pipeline.v2.events.durable.SqliteEventStore,
        substrate: ServeSubstrate,
        clock: SystemClock,
        supervisor: ServiceRunSupervisor,
        cancellations: ServiceRunCancellation?,
        answers: ServiceAnswerSources,
    ): ServiceComposition = try {
        val dbPath = substrate.dbPath
        val controlRoot = substrate.controlRoot
        val controlRootPath = substrate.controlRootPath
        val introspection = composeRuntimeIntrospectionPort(
            eventStore = store,
            controlRoot = controlRootPath,
            clock = clock,
        )
        val operations = ServiceOperations(
            introspection = introspection,
            substrate = {
                ServiceSubstrate(
                    eventStore = dbPath,
                    controlRoot = controlRoot,
                    eventStorePresent = Files.exists(Path.of(dbPath)),
                    controlRootPresent = Files.exists(controlRootPath),
                )
            },
            starts = supervisor,
            cancellations = cancellations,
            providers = answers.providers,
            configurations = RunConfigurationLocator(
                supervisionRoot = substrate.supervisionRoot,
                correlations = EventStoreRunCorrelationReader(dbPath),
            ),
            inputs = answers.inputs?.let {
                ServiceInputAnswers(
                    inputsRoot = it.root,
                    runState = RunStateQuery(introspection)::stateOf,
                    responderOf = it.responderOf,
                )
            },
            credentialSessions = answers.credentialSessions,
            parameterDescriptions = answers.parameterDescriptions,
            toolSessions = answers.toolSessions,
            // The health of this service tells what its closings absorbed: the
            // supervisor's own bounded retention, asked for at question time.
            cleanupDiagnosis = supervisor::cleanupDiagnosis,
        )
        val stores = DurableStores.open(store, controlRootPath, clock)
        val streets = ServiceSubscription(
            lanes = ComposeLanes.forService(store, controlRootPath),
            events = composeEventRecordReadPort(store, stores.lease),
        )
        ServiceComposition.Composed(operations, streets)
    } catch (e: Exception) {
        ServiceComposition.Refused(e.message ?: "the control root cannot be read")
    }
}

/**
 * What the operations of the service answer from, besides the substrate and the runs it supervises.
 *
 * The composition hands each of these to the operations as it receives it, or wraps it over the
 * substrate it composes, so they travel together and none of them is read before the service is
 * composed.
 *
 * @property providers the sessions of the configuration providers.
 * @property inputs where the answers to the input questions are written, and who answers them;
 *   `null` when no authorization may answer an input.
 * @property credentialSessions the sessions of the credential providers; `null` when the service
 *   does not serve them.
 * @property parameterDescriptions what describes the parameters of a script.
 * @property toolSessions the sessions of the tool providers; `null` when the service does not
 *   serve them.
 */
internal class ServiceAnswerSources(
    val providers: ConfigurationProviderSessions,
    val inputs: ServiceInputsBinding?,
    val credentialSessions: CredentialProviderSessions?,
    val parameterDescriptions: ServiceParameterDescriber,
    val toolSessions: ToolProviderSessions? = null,
)

/**
 * What the composition of the service produced.
 */
internal sealed interface ServiceComposition {

    /** The service is composed and it can answer. */
    data class Composed(
        val operations: ServiceOperations,
        val streets: ServiceStreets,
    ) : ServiceComposition

    /** The service cannot be composed, and this says why. */
    data class Refused(val detail: String) : ServiceComposition
}

/**
 * Where the questions of the runs are answered from, and who answers them.
 *
 * The two travel together because an answer is attributed with the label the
 * responder's digest belongs to, and a root without that attribution would
 * record answers nobody can account for. It exists only when some
 * authorization holds the right to answer.
 */
internal class ServiceInputsBinding(
    val root: Path,
    val responderOf: (String?) -> String?,
)
