package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.events.durable.EventStoreAdmission
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.EventStoreRefusal
import dev.rubentxu.pipeline.v2.events.durable.admitEventStore
import dev.rubentxu.pipeline.v2.runtime.InputQuestionLayout
import dev.rubentxu.pipeline.v2.runtime.PipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.PipelineTelemetryFactory
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * How the service opens the world around it.
 *
 * ## Why these travel together
 *
 * Because they are all the answer to ONE question —"what does this service open, and with what
 * may it be replaced in a test?"— and a composition that took them one by one grew a parameter
 * list nobody could read. One value says it once.
 *
 * @property environment the environment the store and the telemetry are opened from.
 * @property brokerOpening how the local credential store is opened.
 * @property telemetryOpening how the telemetry is opened.
 * @property credentialSessions whether the service serves the sessions of the credential
 *   providers, and therefore whether it opens the local store at all.
 * @property toolSessions whether the service serves the sessions of the tool providers. The
 *   sealed composition serves them with the credential sessions even when this is false.
 */
internal data class ServeOpenings(
    val environment: Map<String, String> = System.getenv(),
    val brokerOpening: (Map<String, String>) -> ServiceCredentialAccess = ::openServiceCredentialProvider,
    val telemetryOpening: (Map<String, String>) -> PipelineTelemetry = { PipelineTelemetryFactory.create(it) },
    val credentialSessions: Boolean = false,
    val toolSessions: Boolean = false,
)

/**
 * The opening of the service: the substrate the operator named plus the bindings the
 * policy and the authorizations carry become the composed service, or the refusal that
 * says why it does not start.
 *
 * This opening is the single owner of everything it opens until the composition is
 * handed over: every refusal after the store is open closes what this opening opened —
 * the store, and the credential provider when one was opened — so a service that does
 * not start holds no lock and no secret it did not ask for. The leftovers of an earlier
 * process are swept only once this process holds its socket, because a second service
 * on the same directory fails to bind and must not remove the brokers of the runs of
 * the service that is alive. The telemetry is opened last, once nothing can refuse the
 * composition any more.
 */
internal object ServiceOpenings {

    /**
     * Composes the substrate, the doors and the socket of the service.
     *
     * ## Why the substrate is composed BEFORE the socket exists
     *
     * Because a service that cannot read its substrate would only know how to
     * say that it is alive, and a client would read that as an answer about a
     * run.
     *
     * ## Why the LANE of the store is the lane the service needs
     *
     * Because a service that may cancel runs WRITES to it: the terminal of a
     * cancelled run is a fact and the service is the one that writes it. A
     * service that may not cancel anything opens the same file read-only, and
     * says so when it starts.
     *
     * ## Why every refusal CLOSES the store
     *
     * Because a refusal that leaves the store open leaves a writer thread
     * holding the operator's file, and the process that goes on serving would
     * hold a lock nobody asked it to hold.
     *
     * ## Why the telemetry is opened last, and from the operator's environment only
     *
     * Because it is the one piece nothing else depends on: a refusal before it
     * has nothing to flush, and a service that was not told to export opens
     * nothing. The opt-in is the one the engine already reads, and the service
     * adds no switch of its own.
     */
    fun compose(
        substrate: ServeSubstrate,
        policy: ServiceRunDeclaration,
        authorizations: ServiceAuthorizations,
        clock: SystemClock,
        err: PrintStream,
        openings: ServeOpenings = ServeOpenings(),
    ): ServeComposition {
        val storePurpose = if (authorizations.mayCancelAnyRun) {
            EventStorePurpose.Write
        } else {
            EventStorePurpose.Read
        }
        // The store the operator named has to BE there, also in the lane that
        // writes: that lane CREATES the file it does not find, and a service that
        // creates the substrate it is about to read answers "the run is unknown"
        // about EVERY run, in a store that holds no run at all. A mistyped
        // `--db` has to say that it is not there, and not leave an empty file
        // where the operator kept their facts.
        if (storePurpose == EventStorePurpose.Write && !Files.exists(substrate.dbAbsolute)) {
            val error = CliError.SubstrateUnavailable(
                describeRefusal(EventStoreRefusal.Absent(substrate.dbPath)),
            )
            err.println(error.refusalLines("serve").joinToString("\n"))
            err.println(SERVE_USAGE)
            return ServeComposition.Refused(error.toCliExit())
        }
        val storeAdmission = admitEventStore(substrate.dbPath, storePurpose)
        val store = when (storeAdmission) {
            is EventStoreAdmission.Admitted -> storeAdmission.store
            is EventStoreAdmission.Refused ->
                return refuseServe(CliError.SubstrateUnavailable(describeRefusal(storeAdmission.refusal)), err)
        }

        // The brokers the runs ask their credentials from. They exist ONLY when some
        // authorization grants a credential, because opening the local store needs the
        // passphrase of the operator and a service that grants nothing has no use for it.
        // A service that cannot open the store it was told to hand credentials from does
        // not start: it would refuse every credential of every run instead.
        //
        // With the opt-in of the credential sessions the store is NOT opened: the
        // brokers are composed with no provider behind them, and the only source of
        // a credential is the controller that registered the session of the run.
        val brokers = when (
            val composed = composeServiceBrokers(
                authorizations = authorizations,
                brokersRoot = requireNotNull(substrate.socketAbsolute.parent).resolve(BROKERS_DIRECTORY),
                environment = openings.environment,
                opening = openings.brokerOpening,
                connectedOnly = openings.credentialSessions,
            )
        ) {
            is ServiceBrokers.Composed -> composed
            is ServiceBrokers.Refused -> {
                store.close()
                return refuseServe(CliError.SubstrateUnavailable(composed.detail), err)
            }
        }

        // The sessions of the configuration providers. They are in memory and they
        // belong to this process: the supervisor asks them for the values of a
        // start, and the operations are the door a controller registers and
        // answers through. Only a credential that may start runs can open a
        // session, so a service that grants no such right exposes none.
        val providers = ConfigurationProviderSessions()

        // The sessions of the CREDENTIAL providers, and only when the operator
        // asked for them: without the opt-in the registry does not exist, and every
        // operation about a credential session is refused by name instead of
        // answering from a registry nobody opened.
        val credentialRegistry = if (openings.credentialSessions) CredentialProviderSessions() else null

        // The sessions of the TOOL providers: with their opt-in, and with the credential
        // sessions — a sealed run asks its controller for its environments' tools too, and
        // without the registry only a refusal or the local installations remained.
        val toolRegistry = if (openings.toolSessions || openings.credentialSessions) ToolProviderSessions() else null
        val brokersRoot = requireNotNull(substrate.socketAbsolute.parent).resolve(BROKERS_DIRECTORY)

        // The supervisor of the runs this service starts. It is composed with
        // the SAME store and the SAME control root the questions are answered
        // from, so a run started by a client is a run the service can answer
        // about.
        val supervisor = ServiceAssembly.supervisor(
            policy = policy,
            dbAbsolute = substrate.dbAbsolute,
            controlAbsolute = substrate.controlAbsolute,
            supervisionRoot = substrate.supervisionRoot,
            clock = clock,
            collaborators = ServiceCollaborators(brokers.factory, providers, credentialRegistry, toolRegistry, brokersRoot),
        )

        // The cancellation of a run, and the control port that writes its
        // terminal. They are composed ONLY when some authorization carries the
        // right to cancel: the port writes to the substrate, and a service that
        // may not cancel anything does not open that door.
        val cancellations = if (authorizations.mayCancelAnyRun) {
            ServiceRunCancellation(
                ender = supervisor,
                control = composeRuntimeControlPort(
                    eventStore = store,
                    controlRoot = substrate.controlAbsolute,
                    clock = clock,
                    ownerLabel = "service-cancel",
                ),
            )
        } else {
            null
        }

        // The operations and the streets are composed over the SAME substrate and
        // the SAME authorities the questions are answered from, so a run cannot
        // be "unknown" to one door of the service and "known" to the other.
        val composition = when (
            val composed = ServiceAssembly.service(
                store = store,
                substrate = substrate,
                clock = clock,
                supervisor = supervisor,
                cancellations = cancellations,
                answers = ServiceAnswerSources(
                    providers = providers,
                    inputs = if (authorizations.mayAnswerAnyInput) {
                        ServiceInputsBinding(
                            root = substrate.controlAbsolute.resolve(InputQuestionLayout.INPUTS_DIRECTORY),
                            responderOf = authorizations::labelOfDigest,
                        )
                    } else {
                        null
                    },
                    credentialSessions = credentialRegistry,
                    toolSessions = toolRegistry,
                    parameterDescriptions = ApprovedManifestDescriber(ServiceStartAdmission(policy.scriptsRoot, null)),
                ),
            )
        ) {
            is ServiceComposition.Composed -> composed
            is ServiceComposition.Refused -> {
                store.close()
                closeServiceCredentials(brokers.provider)
                return refuseServe(CliError.SubstrateUnavailable(composed.detail), err)
            }
        }

        val transport = try {
            UnixSocketTransport.bind(Path.of(substrate.socketPath))
        } catch (e: ServiceStartupException) {
            store.close()
            closeServiceCredentials(brokers.provider)
            return refuseServe(CliError.ServiceUnavailable(e.refusal.reason, e.detail), err)
        }
        // The leftovers of an earlier process are swept ONLY once this one holds the socket: a second
        // service on the same directory fails to bind above, and it must not remove the brokers of the
        // runs of the service that is alive.
        sweepBrokerLeftovers(brokers.factory, brokersRoot, toolRegistry != null) { line -> err.println(line) }
        // The telemetry is opened last, once nothing can refuse the composition any more: a refusal
        // before this line has nothing to flush. It is the operator's opt-in (`PIPELINEK_OTEL_ENABLED`)
        // and without it the observer is the one that observes nothing.
        val telemetry = openings.telemetryOpening(openings.environment)
        val observer = if (telemetry.enabled) TelemetryServiceObserver(telemetry) else NoServiceObserver
        val server = ServiceServer(
            transport,
            composition.operations,
            composition.streets,
            authorizations,
            observer = observer,
        )
        return ServeComposition.Composed(
            server,
            supervisor,
            store,
            storePurpose,
            authorizations.size,
            brokers.provider,
            telemetry,
        )
    }
}

/** Prints why the service does not start and gives the exit that says so. */
private fun refuseServe(error: CliError, err: PrintStream): ServeComposition.Refused {
    err.println(error.refusalLines("serve").joinToString("\n"))
    err.println(SERVE_USAGE)
    return ServeComposition.Refused(error.toCliExit())
}

/**
 * The words a refusal of the substrate carries.
 */
private fun describeRefusal(refusal: EventStoreRefusal): String = when (refusal) {
    is EventStoreRefusal.Absent -> "the store is not there: ${refusal.path}"
    is EventStoreRefusal.NoDirectory -> "the directory of the store is not there: ${refusal.path}"
    is EventStoreRefusal.NotReadable -> "the store cannot be read: ${refusal.detail}"
    is EventStoreRefusal.NoEventHistory ->
        "the store holds no event history: the table events is not there: ${refusal.path}"
}
