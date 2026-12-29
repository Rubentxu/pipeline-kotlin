package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.option.OptionResolution
import dev.rubentxu.pipeline.v2.domain.option.OptionResolver
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.dsl.OptionParameters
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.runtime.RunConfigurationOutcome
import dev.rubentxu.pipeline.v2.runtime.durable.environment.EnvironmentConfiguration
import dev.rubentxu.pipeline.v2.service.ServiceProviderReference
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * The preparation of a start: everything a request goes through between being
 * asked for and the child being launched.
 *
 * ## What it owns
 *
 * The pure checks of the configuration, the parameters and the providers the
 * request names, in the order that decides whether the idempotency key is
 * claimed; the claim itself, through the [ServiceStartRegistry]; the
 * resolution of the names, through the [ServiceStartAdmission]; the
 * configuration the provider completes, when the request names one; and,
 * once the caller has taken a slot of the budget, the supervision directory,
 * the snapshots the child reads, the broker of the run, the argv and the
 * request to the port.
 *
 * ## What it does not own
 *
 * The child. Nothing here launches a process, starts a thread or watches a
 * run: preparation ends where the child would begin, and launching,
 * watching and ending are the supervisor's — through the same port and the
 * same threads it already had. There is no second scheduler in this class,
 * because there is nothing to schedule: every step is synchronous and
 * answers in the call that asked.
 *
 * ## The slot, and what a failure between admission and launch leaves behind
 *
 * The budget of supervised runs belongs to the supervisor, and the slot is
 * taken by the caller between [prepare] and [prepareLaunch]. The caller
 * hands [prepareLaunch] the [LaunchOwnership] of the start, and a failure
 * there —a snapshot that cannot be written, a broker that cannot be opened,
 * or any failure after the broker opened— closes that ownership: the broker
 * is closed when it was opened, the slot goes back and the key of the claim
 * is released, each exactly once, so a run that never started leaves no
 * reservation behind: the client can repeat the request with the same key
 * once the cause is fixed. On success the slot stays taken and belongs to
 * the supervision, which gives it back when the child is over. A failure in
 * [prepare] never took a slot, and releases only the key, when a claim was
 * made.
 *
 * ## The order of the checks is the contract
 *
 * The configuration and the parameters are checked first, because their
 * rules are pure and have no effect: a request that is not a request does
 * not occupy the client's idempotency key. Then the key is claimed, because
 * a client that retries with a key the service already answered must get
 * the run that started. Then the names are resolved, and only then is the
 * provider asked: a start that waits for a controller must not hold a slot
 * of the budget while it waits.
 *
 * @property admission the resolution of the names a request carries.
 * @property registry the record of the starts, which claims, completes and
 *   releases the key of a request.
 * @property collaborators the doors the service may have: brokers, provider
 *   sessions and resolver.
 * @property command the command of the child, which builds its argv.
 * @property runPolicy what the operator declared about the supervised runs.
 * @property limits the budgets of the start, among them how long a caller
 *   that waits for the same key waits for the owner.
 * @property supervisionRoot below which the directory of a supervision is made.
 * @property trainingArchiveFor the file the child that trains the shared
 *   class archive writes, or null when this child does not train it. The
 *   decision and the archive stay with the supervisor, which also publishes
 *   what the training child wrote; preparation only asks for the file.
 */
internal class ServiceStartPreparation(
    private val admission: ServiceStartAdmission,
    private val registry: ServiceStartRegistry,
    private val collaborators: ServiceCollaborators,
    private val command: ServiceRunCommand,
    private val runPolicy: ServiceRunPolicy,
    private val limits: ServiceStartLimits,
    private val supervisionRoot: Path,
    private val trainingArchiveFor: (String) -> Path?,
) {

    /** Why a provider a start names cannot serve it, checked before any claim is made. */
    private val providerChecks = StartProviderChecks(collaborators)

    /** What preparing a start came to: an answer, or a start ready to be launched. */
    internal sealed interface PreparationOutcome {

        /** The start is answered without launching: a run that exists, one in flight, or a refusal. */
        data class Answered(val outcome: ServiceStartOutcome) : PreparationOutcome

        /** The start is admitted and resolved, and [prepared] carries everything the launch decides from. */
        data class Ready(val prepared: PreparedStart) : PreparationOutcome
    }

    /**
     * A start that passed every check before the slot: admitted, claimed by
     * its owner, and resolved against its provider when it named one.
     *
     * @property paths the names the admission resolved.
     * @property key the key of the claim, or null when the client chose none.
     * @property digest the fingerprint of the request that was made.
     * @property correlationId the token the child will carry and answer with.
     * @property configuration the configuration of the REQUEST, the one the answer echoes.
     * @property effective the configuration the child is given: the request's, completed by the
     *   provider when the request named one.
     * @property delivered the parameter values the client delivered.
     * @property sensitiveParameters the names whose values must not be persisted.
     * @property binding who asked, as far as the broker of the run is concerned.
     */
    internal data class PreparedStart(
        val paths: ServiceStartAdmissionOutcome.Admitted,
        val key: String?,
        val digest: String,
        val correlationId: String,
        val configuration: RunConfiguration,
        val effective: EffectiveConfiguration,
        val delivered: Map<String, String>,
        val sensitiveParameters: List<String>,
        val binding: BrokerBinding,
    )

    /** What preparing the launch came to. */
    internal sealed interface LaunchOutcome {

        /** Everything the launch decides from is ready, and nothing has been launched yet. */
        data class Prepared(val launch: PreparedLaunch) : LaunchOutcome

        /** The launch does not happen, and the refusal says why. The slot and the key are already released. */
        data class Refused(val outcome: ServiceStartOutcome) : LaunchOutcome
    }

    /**
     * A launch that is ready: directory, snapshots, broker, argv and request
     * to the port are made, and no child exists yet.
     *
     * @property prepared the start this launch belongs to.
     * @property supervisionId the name of the supervision, after its correlation.
     * @property watcher the watcher that reads the receipt of the child.
     * @property lease the broker of the run, or null when the service has none.
     * @property training the file this child writes the shared class archive to, or null.
     * @property taskRequest the request to the port for the child.
     */
    internal data class PreparedLaunch(
        val prepared: PreparedStart,
        val supervisionId: String,
        val watcher: LaunchWatcher,
        val lease: RunBrokerLease?,
        val training: Path?,
        val taskRequest: TaskExecutionRequest,
    )

    /**
     * Prepares the start [request] asks for, up to —but not including— taking
     * a slot of the budget.
     *
     * A request that is answered here is answered completely: a run that
     * already exists under its key, a run in flight under its key that this
     * caller waits for, a conflict, or a refusal. A refusal before the claim
     * leaves the key free; a refusal after it releases the key, so the
     * client can repeat the request with the same key.
     */
    internal fun prepare(request: ServiceStartRequest): PreparationOutcome {
        // The rules of the configuration are checked BEFORE anything else,
        // and the reason is the ORDER: they have no effect, so a request
        // that breaks them never becomes a claim, and the client keeps a
        // key it can retry with.
        val configuration = when (val outcome = RunConfiguration.of(request.configuration)) {
            is RunConfigurationOutcome.Accepted -> outcome.configuration
            is RunConfigurationOutcome.Refused -> return PreparationOutcome.Answered(
                ServiceStartOutcome.Refused(
                    ServiceRefusal.RunConfigurationRefused(
                        outcome.refusal.reason,
                        outcome.refusal.detail,
                    ),
                ),
            )
        }
        // The PARAMETERS are checked next, and for the same reason as the
        // configuration: the rules are pure and they have no effect, so a
        // request that breaks them never becomes a claim.
        //
        // What they are checked against is the CONTRACT the client carries,
        // and not the declaration of the script: the service does not compile
        // the scripts it is asked about, and describing one is compiling it.
        //
        // A request that delivers values WITHOUT the contract is refused
        // before it is checked: the service cannot check what it cannot
        // know, and taking the values on faith is not something it does.
        if (request.parameters.isNotEmpty() && request.parameterContract.isEmpty()) {
            return PreparationOutcome.Answered(
                ServiceStartOutcome.Refused(
                    ServiceRefusal.ParametersRefused(
                        "the-service-has-no-contract-for-these-parameters",
                        "the service does not compile the scripts it is asked about, so it cannot " +
                            "know the parameters a script declares; the request has to carry the " +
                            "declaration the client knows",
                    ),
                ),
            )
        }
        when (val outcome = checkParameters(request.parameters, request.parameterContract)) {
            is RunInputsOutcome.Accepted -> Unit
            is RunInputsOutcome.Refused -> return PreparationOutcome.Answered(
                ServiceStartOutcome.Refused(
                    ServiceRefusal.ParametersRefused(
                        outcome.refusal.reason,
                        outcome.refusal.detail,
                    ),
                ),
            )
        }
        // The provider reference is checked next, and for the same reason: the check is pure.
        // What it decides is which keys the PROVIDER is asked for — the ones the request did not
        // set itself — and whether the merged configuration can possibly be legal.
        val plan = when (val outcome = planProvider(request.configurationProvider, configuration)) {
            is ProviderPlan.Refused -> return PreparationOutcome.Answered(
                ServiceStartOutcome.Refused(outcome.refusal),
            )
            else -> outcome
        }
        // The credential and tool providers are checked here too, for the same reason: the
        // checks are pure, and a start that names a controller which is not there never
        // becomes a claim — and never runs with another source instead.
        providerChecks.checkProviders(request)?.let { refusal ->
            return PreparationOutcome.Answered(ServiceStartOutcome.Refused(refusal))
        }
        val digest = ServiceRunSupervisor.digestOf(
            request.script,
            request.workspace,
            configuration,
            request.parameterContract,
            request.parameters,
            ProviderBindings(
                configurationProvider = request.configurationProvider,
                credentialProvider = request.credentialProvider,
                toolProvider = request.toolProvider,
                stashes = request.stashes,
            ),
            request.sensitiveParameters,
        )
        val key = request.idempotencyKey?.let {
            ServiceRunSupervisor.registryKeyOf(request.credentialDigest, it)
        }
        // The correlation is chosen BEFORE the claim, because the claim is
        // written to the file: a claim that does not say which run it may
        // have started cannot be reconciled by anybody.
        val correlationId = UuidCorrelationIdGenerator().next().value

        if (key != null) {
            when (val claim = registry.claim(key, digest, correlationId)) {
                is ServiceStartClaim.Known -> return PreparationOutcome.Answered(
                    acceptedOf(
                        claim.record,
                        configuration,
                        request.parameters,
                        request.stashes,
                        request.toolProvider,
                    ),
                )

                is ServiceStartClaim.Conflict -> return PreparationOutcome.Answered(
                    ServiceStartOutcome.Refused(
                        ServiceRefusal.IdempotencyConflict(request.idempotencyKey),
                    ),
                )

                // The refusal says what the operator has to do with the run
                // this key may have started: the correlation that finds it
                // and the operations that reconcile it. A client that is
                // told that the effect is unknown and nothing else has to
                // ask the operator what to do, and the operator has to look
                // for an answer the service already knows.
                is ServiceStartClaim.EffectUnknown -> return PreparationOutcome.Answered(
                    ServiceStartOutcome.Refused(
                        ServiceRefusal.RunStartRefused(
                            "the-effect-of-this-key-is-unknown",
                            "a start of this key was claimed and the service cannot tell whether " +
                                "it started a run; that run may still be alive; " +
                                claim.reconciliation,
                        ),
                    ),
                )

                is ServiceStartClaim.Awaiting -> return PreparationOutcome.Answered(
                    awaitOf(
                        claim.future,
                        configuration,
                        request.parameters,
                        request.stashes,
                        request.toolProvider,
                    ),
                )

                is ServiceStartClaim.Refused -> return PreparationOutcome.Answered(
                    ServiceStartOutcome.Refused(
                        ServiceRefusal.RunStartRefused(
                            "the-start-cannot-be-recorded",
                            "the claim of this key could not be written, and a start that cannot be " +
                                "remembered is a start that cannot be promised: ${claim.cause}",
                        ),
                    ),
                )

                is ServiceStartClaim.Owner -> Unit
            }
        }

        val admitted = admission.admit(request.script, request.workspace, request.stashes)
        if (admitted is ServiceStartAdmissionOutcome.Refused) {
            if (key != null) registry.fail(key, admitted.refusal)
            return PreparationOutcome.Answered(ServiceStartOutcome.Refused(admitted.refusal))
        }
        val paths = admitted as ServiceStartAdmissionOutcome.Admitted

        // The provider is asked AFTER the claim and the admission and BEFORE a slot is taken:
        // a start that is already answered, or that names a script which is not there, must not
        // wake a controller, and a start that waits for a controller must not hold a slot of the
        // budget while it waits. A resolution that fails releases the key, so the client can
        // repeat the request with the same key once the provider is back.
        val effective = when (val outcome = resolveEffective(plan, request, configuration)) {
            is EffectiveOutcome.Resolved -> outcome.effective
            is EffectiveOutcome.Refused -> {
                if (key != null) registry.fail(key, outcome.refusal)
                return PreparationOutcome.Answered(ServiceStartOutcome.Refused(outcome.refusal))
            }
        }

        return PreparationOutcome.Ready(
            PreparedStart(
                paths = paths,
                key = key,
                digest = digest,
                correlationId = correlationId,
                configuration = configuration,
                effective = effective,
                delivered = request.parameters,
                sensitiveParameters = request.sensitiveParameters,
                binding = BrokerBinding(
                    request.credentialDigest,
                    request.credentialProvider,
                    request.toolProvider,
                ),
            ),
        )
    }

    /**
     * Prepares the launch of [prepared]: its supervision directory, the
     * snapshots the child reads, the broker of the run, the argv and the
     * request to the port.
     *
     * The caller took a slot of the budget before this call and hands this
     * launch its [LaunchOwnership]. A failure here gives that slot back,
     * closes the broker when it was opened and releases the key of the
     * claim, each exactly once through the ownership, so the client is free
     * to repeat the request with the same key. On success the slot stays
     * taken: the supervision gives it back when the child is over.
     *
     * Nothing is launched here and nothing is watched: no child exists yet
     * when this returns.
     */
    internal fun prepareLaunch(prepared: PreparedStart, ownership: LaunchOwnership): LaunchOutcome =
        try {
            prepareLaunchOrRefuse(prepared, ownership)
        } catch (failure: Exception) {
            // A failure no step named still owes the caller a refusal, and
            // still owes the ownership its closing: the broker may already
            // be open, and a launch that raised instead of refusing would
            // leave the slot, the broker and the key reserved by a run that
            // never started. The first cause travels in the refusal, and
            // the ownership settles each reservation exactly once.
            val refusal = ServiceRefusal.RunStartRefused(
                "the-child-could-not-be-launched",
                failure.message ?: "the run's process could not be started",
            )
            ownership.failBeforeTransfer(refusal)
            LaunchOutcome.Refused(ServiceStartOutcome.Refused(refusal))
        }

    /** The launch preparation proper, under the ownership [prepareLaunch] settles on failure. */
    private fun prepareLaunchOrRefuse(prepared: PreparedStart, ownership: LaunchOwnership): LaunchOutcome {
        // The supervision's own identity is the CORRELATION the request
        // carries: the child publishes it in the run's own history, and a
        // directory named after it can be found again after the service
        // restarts. A name the service invented here would know only this
        // process, and the facts inside the directory would be there with
        // nobody able to name them.
        val supervisionId = supervisionDirectoryName(prepared.correlationId)
        // The supervision's own directory: the port writes the child's
        // result there, and the child's error output goes next to it. It is
        // under the service's own directory, so it is the operator's.
        val supervisionDir = supervisionRoot.resolve(supervisionId)
        try {
            Files.createDirectories(supervisionDir)
        } catch (_: Exception) {
            // The directory is where the port writes its result; if it
            // cannot be made, the port will fail on its own and the start
            // is refused with what the port said.
        }

        // The snapshots the child reads, written BEFORE the child is launched.
        val snapshots = when (
            val outcome = snapshotsOf(
                supervisionDir,
                ownership,
                prepared.effective,
                prepared.delivered,
                prepared.sensitiveParameters,
            )
        ) {
            is SnapshotsOutcome.Written -> outcome
            is SnapshotsOutcome.Refused -> return LaunchOutcome.Refused(
                ServiceStartOutcome.Refused(outcome.refusal),
            )
        }

        // The broker of the run is opened AFTER the snapshots and BEFORE the
        // argv, because the argv names its directory. A broker that cannot be
        // opened stops the run: a run that was promised credentials it will
        // never be given would only fail later, inside a step, with less to
        // say about why.
        val lease = when (val opening = openBroker(ownership, prepared.binding, prepared.correlationId)) {
            is BrokerOpening.Opened -> opening.lease.also { ownership.attachLease(it) }
            is BrokerOpening.Refused -> return LaunchOutcome.Refused(
                ServiceStartOutcome.Refused(opening.refusal),
            )
        }

        // The archive of the distribution: the child maps it, and the FIRST
        // child also writes it, because the child is the one that compiles and
        // the archive only knows the compiler when something compiled with it.
        val training = trainingArchiveFor(supervisionId)
        val argv = command.argvFor(
            prepared.paths.script,
            prepared.paths.workspace,
            prepared.correlationId,
            runPolicy,
            // The snapshot is written for EVERY run, and the child is given it
            // only when it carries values: the argv of a plain run is the argv
            // it always was.
            snapshots.configuration.takeIf { !prepared.effective.configuration.isEmpty },
            snapshots.parameters,
            lease?.directory?.takeIf { lease.servesCredentials },
            training,
            prepared.paths.stashes,
            lease?.directory?.takeIf { lease.servesTools },
            // The configured catalogue crosses into the child absolute, so it means the same file there.
            EnvironmentConfiguration.cataloguePath()?.toAbsolutePath(),
        )
        val watcher = LaunchWatcher(supervisionDir.resolve(ServiceRunSupervisor.CHILD_LOG_NAME))
        val taskRequest = taskRequestOf(supervisionId, argv, prepared.paths.script)
        return LaunchOutcome.Prepared(
            PreparedLaunch(prepared, supervisionId, watcher, lease, training, taskRequest),
        )
    }

    /**
     * Which keys the provider is asked for, decided without any effect.
     *
     * A key the request set itself is never asked: the explicit value has precedence and the
     * provider is not told it exists. The merged shape —the explicit entries plus the keys to
     * ask, with an empty value standing for the one the provider will give— goes through the
     * rules of the configuration, so a name that could never be legal, or a merge that would
     * exceed the limit of entries, is refused before the idempotency key is claimed.
     */
    private fun planProvider(reference: ServiceProviderReference?, explicit: RunConfiguration): ProviderPlan {
        if (reference == null) return ProviderPlan.Nothing
        if (reference.keys.isEmpty()) {
            return ProviderPlan.Refused(
                ServiceRefusal.RunConfigurationRefused(
                    "provider-has-no-keys",
                    "a provider reference must name at least one key to resolve",
                ),
            )
        }
        val toAsk = reference.keys.distinct().filter { it !in explicit.values }
        when (val outcome = RunConfiguration.of(explicit.values + toAsk.associateWith { "" })) {
            is RunConfigurationOutcome.Accepted -> Unit
            is RunConfigurationOutcome.Refused -> return ProviderPlan.Refused(
                ServiceRefusal.RunConfigurationRefused(outcome.refusal.reason, outcome.refusal.detail),
            )
        }
        return if (toAsk.isEmpty()) ProviderPlan.Nothing else ProviderPlan.Ask(toAsk)
    }

    /**
     * The configuration the run will be given: the explicit one, completed by the provider.
     *
     * ## What the provider can and cannot do
     *
     * It is asked for exactly the keys of the plan, through the session the SAME credential
     * registered under the name the request gave: there is no lookup by name across
     * credentials and no fallback to another provider, and a resolution that fails stops the
     * start. What it answers is merged under the explicit entries and goes through the rules of
     * the configuration again, so the snapshot the run keeps is the one that was validated.
     */
    private fun resolveEffective(
        plan: ProviderPlan,
        request: ServiceStartRequest,
        explicit: RunConfiguration,
    ): EffectiveOutcome {
        if (plan !is ProviderPlan.Ask) return EffectiveOutcome.Resolved(EffectiveConfiguration(explicit, null))
        val provider = checkNotNull(request.configurationProvider).provider
        val resolver = collaborators.configurations
        if (resolver == null || request.credentialDigest.isBlank()) {
            return EffectiveOutcome.Refused(
                ServiceRefusal.RunConfigurationRefused(
                    "provider-not-registered",
                    "no live session of the provider '$provider' exists for this credential",
                ),
            )
        }
        val resolution = try {
            resolver.resolve(request.credentialDigest, provider, plan.keys)
        } catch (_: Exception) {
            return EffectiveOutcome.Refused(
                ServiceRefusal.RunConfigurationRefused(
                    "provider-resolution-failed",
                    "the provider '$provider' could not be asked for its values",
                ),
            )
        }
        return when (resolution) {
            is ProviderResolution.Refused -> EffectiveOutcome.Refused(
                ServiceRefusal.RunConfigurationRefused(resolution.reason, resolution.detail),
            )

            is ProviderResolution.Resolved -> mergeResolved(explicit, plan, resolution)
        }
    }

    private fun mergeResolved(
        explicit: RunConfiguration,
        plan: ProviderPlan.Ask,
        resolution: ProviderResolution.Resolved,
    ): EffectiveOutcome {
        if (resolution.values.keys != plan.keys.toSet()) {
            // The resolver promises exactly the keys it was asked: a value for a key nobody
            // asked is not configuration the request delivered, and it is not applied.
            return EffectiveOutcome.Refused(
                ServiceRefusal.RunConfigurationRefused(
                    "provider-answer-unexpected",
                    "the provider answered keys other than the ones it was asked",
                ),
            )
        }
        val merged = when (val outcome = RunConfiguration.of(explicit.values + resolution.values)) {
            is RunConfigurationOutcome.Accepted -> outcome.configuration
            is RunConfigurationOutcome.Refused -> return EffectiveOutcome.Refused(
                ServiceRefusal.RunConfigurationRefused(outcome.refusal.reason, outcome.refusal.detail),
            )
        }
        val origins = LinkedHashMap<String, RunConfigurationOrigin>()
        explicit.values.keys.sorted().forEach { name ->
            origins[name] = RunConfigurationOrigin(RunConfigurationReader.ORIGIN_REQUEST, RunConfigurationReader.TYPE_TEXT)
        }
        plan.keys.sorted().forEach { name ->
            origins[name] = RunConfigurationOrigin(
                RunConfigurationReader.ORIGIN_PROVIDER,
                resolution.provenance.types[name] ?: RunConfigurationReader.TYPE_TEXT,
            )
        }
        val provenance = RunConfigurationProvenance(
            provider = resolution.provenance.provider,
            revision = resolution.provenance.revision,
            sourceDigest = resolution.provenance.digest,
            origins = origins,
        )
        return EffectiveOutcome.Resolved(EffectiveConfiguration(merged, provenance))
    }

    /**
     * The check of the [values] of a request against the [contract] it carries.
     *
     * ## Why the check applies the contract's DEFAULTS
     *
     * Because the contract is the declaration the client knows, and the values of a request
     * are the values the client delivered: the effective values of the REQUEST are the
     * delivered ones plus the defaults of that declaration.
     *
     * The script's own declaration is verified by the child, and the effective values of the RUN
     * are the ones of the script. A client whose contract differs from the script gets a run
     * that refuses to start, and the operator's log says why.
     *
     * ## When the child's check happens
     *
     * AFTER the script's own top-level body ran, and BEFORE any step of the run ran. The
     * declaration of a pipeline is built while the author's body runs —that is when the
     * `pipeline { }` block is constructed— so the child cannot know it any earlier, and the
     * check that is refused here is refused before the first step, not before the author's
     * code.
     */
    private fun checkParameters(
        values: Map<String, String>,
        contract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec>,
    ): RunInputsOutcome {
        if (values.isEmpty() && contract.isEmpty()) return RunInputsOutcome.Accepted(RunInputs.EMPTY)
        // The LOCAL rules are judged first, with the same preparation the command line
        // applies: a wrong type, an unknown name, an invalid dependency, a delivered
        // inactive parameter or a missing obligation is refused by name here, before any
        // provider is asked. The refusal travels in the outcome's own vocabulary, and no
        // delivered value is echoed in it.
        RunInputs.localRefusal(contract, values)?.let { refusal ->
            return RunInputsOutcome.Refused(refusal)
        }
        // The options are resolved against the ONE registry the composition authorizes —
        // the same set the child resolves against when it checks the run against the
        // script's own declaration — so the service cannot admit a value the child would
        // refuse, nor refuse one the child would admit. A resolution the registry refuses
        // is reported in the outcome's own vocabulary, with the authority's detail: the
        // service answers outcomes, it does not print refusals.
        val effective = OptionParameters.effectiveValues(contract, values)
        val options = when (
            val resolution = OptionResolver.resolveAll(
                contract,
                effective,
                OptionProviderComposition.authorized(),
            )
        ) {
            is OptionResolution.Available -> resolution.options
            is OptionResolution.Refused -> return RunInputsOutcome.Refused(
                RunInputsRefusal.TheOptionsWereNotResolved(
                    resolution.refusal.parameter,
                    resolution.refusal.detail,
                ),
            )
        }
        return RunInputs.of(contract, values, options)
    }

    /**
     * The broker of a run that is about to be launched.
     *
     * A service without brokers opens none and the run goes on without one. A broker that
     * cannot be opened stops the run BEFORE its child exists: the slot the budget gave to the
     * run goes back and the key of the claim is released, so the client may ask again once the
     * operator has fixed the cause. The words of the refusal are the fixed ones of the failure.
     */
    private fun openBroker(ownership: LaunchOwnership, binding: BrokerBinding, correlationId: String): BrokerOpening =
        try {
            BrokerOpening.Opened(openLease(binding, correlationId))
        } catch (failure: RunBrokerLeaseException) {
            val refusal = ServiceRefusal.RunStartRefused(
                "the-credential-broker-could-not-start",
                failure.message ?: "the credential broker of the run could not be started",
            )
            ownership.failBeforeTransfer(refusal)
            BrokerOpening.Refused(refusal)
        }

    /**
     * The lease of a run: with the service's own providers, with the connected providers the
     * request named, or none.
     *
     * A request that names a controller gets a provider of its own, bound to the identity that
     * started the run and to the run itself, which the lease closes when the run is over. The
     * checks before the claim made sure the pieces exist; a missing piece here is a broker that
     * cannot be opened, and never a run that goes on with another source.
     *
     * The two brokers travel in one lease but are opened independently: a run that named only a
     * tool provider of a service that was not sealed is given a lease that serves tools and no
     * credential broker, so its credential seam is the one it would have had with no broker at
     * all; a sealed run is given a credential broker with empty grants and no local provider, so
     * its child never opens the local store, granted or not; and a run that named only a
     * credential provider is given no tool broker and resolves its tools locally.
     */
    private fun openLease(binding: BrokerBinding, correlationId: String): RunBrokerLease? {
        val factory = collaborators.brokers
        if (binding.credentialProvider == null && binding.toolProvider == null) {
            return factory?.open(binding.clientDigest)
        }
        val owner = binding.clientDigest?.takeIf { it.isNotBlank() }
            ?: throw RunBrokerLeaseException("the connected provider of the run is not available")
        val toolPort = binding.toolProvider?.let { name ->
            val sessions = collaborators.toolSessions
                ?: throw RunBrokerLeaseException("the connected tool provider of the run is not available")
            // An acquisition renewed past the life of its run would answer a run that is already over.
            ConnectedToolProvider(
                sessions,
                owner,
                name,
                correlationId,
                runDeadlineAtMillis = System.currentTimeMillis() + runPolicy.deadlineMillis,
            )
        }
        val credentialProviderName = binding.credentialProvider
        return if (credentialProviderName != null) {
            val sessions = collaborators.credentialSessions
            if (sessions == null || factory == null) {
                toolPort?.close()
                throw RunBrokerLeaseException("the connected credential provider of the run is not available")
            }
            factory.openForRun(
                clientDigest = binding.clientDigest,
                credentialProvider = ConnectedCredentialProvider(
                    sessions,
                    owner,
                    credentialProviderName,
                    correlationId,
                    factory.grantsFor(binding.clientDigest),
                ),
                ownsCredential = true,
                toolPort = toolPort,
                serveCredentials = true,
            )
        } else if (factory != null) {
            factory.openForRun(
                clientDigest = binding.clientDigest,
                credentialProvider = factory.localProvider(),
                ownsCredential = false,
                toolPort = toolPort,
                serveCredentials = true,
            )
        } else {
            val root = collaborators.brokersRoot
            if (root == null || toolPort == null) {
                throw RunBrokerLeaseException("the tool broker of the run could not be started")
            }
            // A sealed service never sends a remote run back to the local store, granted or not.
            val sealed = collaborators.credentialSessions != null
            RunBrokerLease.open(
                root = root,
                grants = emptySet(),
                provider = null,
                toolPort = toolPort,
                serveCredentials = sealed,
                ownsToolPort = true,
            )
        }
    }

    /** Who asked for the run, as far as its broker is concerned. */
    internal class BrokerBinding(
        val clientDigest: String?,
        val credentialProvider: String?,
        val toolProvider: String? = null,
    )

    /** What opening the broker of a run came to. */
    private sealed interface BrokerOpening {

        /** The broker is open, or the service has none ([lease] is null). */
        class Opened(val lease: RunBrokerLease?) : BrokerOpening

        /** The broker could not be opened and the run does not start. */
        class Refused(val refusal: ServiceRefusal.RunStartRefused) : BrokerOpening
    }

    /** The request to the port for the child of [script], supervised under [supervisionId]. */
    private fun taskRequestOf(supervisionId: String, argv: List<String>, script: Path): TaskExecutionRequest =
        TaskExecutionRequest(
            task = TaskSpec.ExecTask(argv),
            runId = RunId(supervisionId),
            opId = supervisionId,
            attempt = 0,
            timeoutMs = runPolicy.deadlineMillis,
            env = emptyMap(),
            workspaceRoot = script.parent?.toString(),
        )

    /**
     * Closes the broker of a run, if it had one.
     *
     * A broker that cannot be closed is not the run's failure: what it left on
     * disk is swept when the service starts again, and the token it served is
     * useless once the child is over.
     */
    internal fun closeLease(lease: RunBrokerLease?) {
        try {
            lease?.close()
        } catch (_: Exception) {
            // Swept at the next start; failing here would skip the facts that must stay true.
        }
    }

    /**
     * The snapshots the CHILD reads, written before the child is launched.
     *
     * They are two files and not one, because they are two different things: the
     * configuration is what the steps of the run will SEE, and the parameters are what the
     * pipeline DECLARES it accepts. The child checks the parameters against the declaration
     * of the script, and the declaration is a product of the child's own compilation.
     *
     * The configuration is recorded for EVERY run and the parameters only for a run that
     * was given some: the configuration is what the door answers about, and a record that
     * exists only when there is something to record cannot say that there was nothing.
     * The argv of a plain run is the argv it always was either way: the option that names
     * a snapshot is only there when the snapshot carries values.
     *
     * A snapshot that cannot be written stops the run, because a run whose values do not
     * exist is a run that cannot be promised: the child that does not receive them cannot
     * check them against the declaration. The slot the budget gave to it goes back and the
     * key is released, so the client is free to repeat the request with the same key.
     *
     * ## Which refusal the client sees
     *
     * The one that names what the client ASKED for: the configuration it gave comes first,
     * the parameters it gave come second, and the record of a run that was given no
     * configuration is written last. A client that sent only parameters is told that its
     * parameters could not be written, not that a configuration it never sent could not.
     */
    private fun snapshotsOf(
        supervisionDir: Path,
        ownership: LaunchOwnership,
        effective: EffectiveConfiguration,
        delivered: Map<String, String>,
        sensitiveParameters: List<String>,
    ): SnapshotsOutcome {
        val given = if (effective.configuration.isEmpty) null else writeSnapshot(supervisionDir, ownership, effective)
        if (given is ConfigurationSnapshotOutcome.Refused) return SnapshotsOutcome.Refused(given.refusal)
        val parametersSnapshot = when (
            val outcome = writeInputsSnapshot(supervisionDir, ownership, delivered, sensitiveParameters)
        ) {
            is SnapshotOutcome.None -> null
            is SnapshotOutcome.Written -> outcome.path
            is SnapshotOutcome.Refused -> return SnapshotsOutcome.Refused(outcome.refusal)
        }
        val configurationSnapshot = when (val outcome = given ?: writeSnapshot(supervisionDir, ownership, effective)) {
            is ConfigurationSnapshotOutcome.Written -> outcome.path
            is ConfigurationSnapshotOutcome.Refused -> return SnapshotsOutcome.Refused(outcome.refusal)
        }
        return SnapshotsOutcome.Written(configurationSnapshot, parametersSnapshot)
    }

    /**
     * The snapshot of the configuration, written BEFORE the child is launched.
     *
     * ## Why EVERY run gets a snapshot
     *
     * Because the snapshot is the RECORD of what the run was given, and a
     * record that exists only when there is something to record cannot say
     * that there was nothing: the door that answers where the configuration
     * of a run came from would have to tell "the run was given nothing" from
     * "the record is gone", and the first is a fact about the run while the
     * second is an accident. A snapshot that says "no values" is the record
     * of a run that was given nothing.
     *
     * ## Why the child is not given the snapshot of a plain run
     *
     * Because the argv of a plain run is the argv it always was, and the
     * behaviour of a run that was given nothing is the behaviour it always
     * had. The snapshot is written either way; the option that names it is
     * only there when the snapshot carries values.
     *
     * ## Why a snapshot that cannot be written stops the run
     *
     * Because a run whose configuration does not exist is a run that cannot
     * be promised. The slot the budget gave to it goes back and the key is
     * released, so the client is free to repeat the request with the same
     * key.
     */
    private fun writeSnapshot(
        supervisionDir: Path,
        ownership: LaunchOwnership,
        effective: EffectiveConfiguration,
    ): ConfigurationSnapshotOutcome {
        val path = supervisionDir.resolve(ServiceRunSupervisor.RUN_CONFIG_NAME)
        return try {
            writeRunConfiguration(path, effective)
            ConfigurationSnapshotOutcome.Written(path)
        } catch (failure: Exception) {
            // The ownership of the launch is closed: the slot the budget gave
            // to this run goes back and the key is released, because the run
            // is NOT going to happen. A budget that keeps the slot of a run
            // that never started is a budget that leaks.
            val refusal = ServiceRefusal.RunConfigurationRefused(
                "the-configuration-cannot-be-written",
                "the snapshot of the configuration could not be written, and a run whose " +
                    "configuration does not exist is a run that cannot be promised: " +
                    (failure.message ?: failure.javaClass.simpleName),
            )
            ownership.failBeforeTransfer(refusal)
            ConfigurationSnapshotOutcome.Refused(refusal)
        }
    }

    /**
     * Writes the snapshot of the PARAMETERS at [path].
     *
     * ## Why it is a FILE and not the argv
     *
     * Because the argv of a process is readable by any user of the machine through
     * `/proc/<pid>/cmdline`, and the argv carries the PATH of the snapshot, which is a path
     * inside the service's own directory. The values themselves stay in the file.
     *
     * ## Why it is written the way the registry writes its own
     *
     * Because a file that is created and only THEN chmod'ed has a window in which it exists
     * with the mode of the umask and with the content inside. The recipe is the one the
     * product already uses: a temporary file created with the mode it will keep, the content
     * written into it, and an ATOMIC move into place.
     *
     * ## Why a snapshot that cannot be written stops the run
     *
     * Because the child checks the values against the declaration of the SCRIPT, and a
     * child that does not receive them cannot check them: a run that would run with
     * parameters nobody delivered is not a run that can be promised.
     *
     * ## The names the request declared sensitive are ABSENT, never masked
     *
     * Because this file outlives the delivery: it rests in the supervision's directory
     * after the child has read it, and a value that rests there in clear is a value
     * published to whoever can read that directory. A name in [sensitiveParameters] is
     * therefore EXCLUDED from the snapshot —absent, not replaced by a marker— because a
     * marker would be delivered to the child AS the value: a text parameter would run
     * with the placeholder in silence, and silence about a wrong value is worse than
     * absence. Absence speaks the declaration's own language: the child applies the
     * default the script declares, or the parameter is absent, or —when the declaration
     * requires it and no other channel serves it— the child refuses the run by name. No
     * name is invented and none is guessed: only the names the request declared are
     * excluded, and a request that declares none writes the snapshot of today, byte for
     * byte. The values are still CHECKED whole, before this point: excluding a name from
     * the file does not weaken the check the request already passed.
     */
    private fun writeInputsSnapshot(
        supervisionDir: Path,
        ownership: LaunchOwnership,
        delivered: Map<String, String>,
        sensitiveParameters: List<String>,
    ): SnapshotOutcome {
        val sensitive = sensitiveParameters.toSet()
        val persisted = delivered.filterKeys { it !in sensitive }
        if (persisted.isEmpty()) return SnapshotOutcome.None
        val path = supervisionDir.resolve(ServiceRunSupervisor.RUN_INPUTS_NAME)
        return try {
            writeRunInputsSnapshot(path, persisted)
            SnapshotOutcome.Written(path)
        } catch (failure: Exception) {
            val refusal = ServiceRefusal.ParametersRefused(
                "the-parameters-cannot-be-written",
                "the snapshot of the parameters could not be written, and a run that does not " +
                    "receive the parameters it was asked for is not a run that can be " +
                    "promised: " + (failure.message ?: failure.javaClass.simpleName),
            )
            ownership.failBeforeTransfer(refusal)
            SnapshotOutcome.Refused(refusal)
        }
    }

    /**
     * Writes the snapshot of the [effective] configuration at [path].
     *
     * ## Why the file is written the way the registry writes its own
     *
     * Because a file that is created and only THEN chmod'ed has a window in
     * which it exists with the mode of the umask and with the content
     * inside, and another user of the machine can read it in that window.
     * The recipe is the one the product already uses: a temporary file
     * created with the mode it will keep, the content written into it, and
     * an ATOMIC move into place. The file is therefore never visible under
     * any other mode.
     *
     * ## What the file holds
     *
     * The schema of the document and the values, and —only when a provider took part— the
     * provenance of every key. It is a document the CHILD reads, and the child re-validates
     * it: the disk is not an authority, and a file that the service wrote is still a file on
     * the disk.
     */
    private fun writeRunConfiguration(path: Path, effective: EffectiveConfiguration) {
        val directory = checkNotNull(path.parent) { "the snapshot has no directory" }
        val document = runConfigurationDocument(effective.configuration.values, effective.provenance)
        val temporary = Files.createTempFile(directory, ServiceRunSupervisor.RUN_CONFIG_NAME, ".tmp")
        try {
            Files.setPosixFilePermissions(
                temporary,
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                ),
            )
            Files.writeString(temporary, document.toString())
            try {
                Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /**
     * The answer of a request whose run is already known.
     *
     * The [configuration] is the one of the REQUEST that is being answered
     * and not one the service remembered: the fingerprint of the request
     * covers the configuration, so a request that reaches this point with
     * another configuration was refused as a conflict before it got here.
     * That is what lets the answer echo the configuration without the
     * service keeping the client's values in a record of its own.
     */
    internal fun acceptedOf(
        record: ServiceStartRecord,
        configuration: RunConfiguration,
        parameters: Map<String, String>,
        stashes: List<String>,
        toolProvider: String? = null,
    ): ServiceStartOutcome.Accepted =
        ServiceStartOutcome.Accepted(
            record.runId,
            record.correlationId,
            record.ownerId,
            record.startedAtMs,
            configuration,
            parameters,
            stashes,
            toolProvider,
        )

    /**
     * The answer of a request that found another start of the SAME key in
     * flight.
     *
     * The wait is the answer of the request that OWNS the start, and it is
     * the failure of that start when it failed: a client that is told "it
     * did not finish in time" about a start that is known to have failed
     * would wait for a run that will never come.
     *
     * The failure that travels back is the refusal the owner read, with
     * its NAME: a client that decides whether to try again by the name of
     * the refusal is not told one thing by the owner and another by the
     * waiter, because the two are the same fact told twice.
     */
    internal fun awaitOf(
        future: CompletableFuture<ServiceStartRecord>,
        configuration: RunConfiguration,
        parameters: Map<String, String>,
        stashes: List<String>,
        toolProvider: String? = null,
    ): ServiceStartOutcome {
        return try {
            acceptedOf(
                future.get(limits.startDeadlineMillis, TimeUnit.MILLISECONDS),
                configuration,
                parameters,
                stashes,
                toolProvider,
            )
        } catch (failure: Exception) {
            val cause = (failure as? ExecutionException)?.cause
            if (cause is ServiceStartFailed) {
                return ServiceStartOutcome.Refused(cause.refusal)
            }
            ServiceStartOutcome.Refused(
                ServiceRefusal.RunStartRefused(
                    "the-other-start-did-not-finish",
                    cause?.message ?: "the start of this key did not finish in time",
                ),
            )
        }
    }

}

/**
 * What the snapshot of the configuration turned out to be.
 *
 * A run with no configuration has no snapshot, a run with one has the file
 * the child reads, and a run whose snapshot could not be written has a
 * refusal and no run at all.
 */
/**
 * The two files the child reads before it runs.
 *
 * They are written together because they are written at the same moment and for the same
 * reason: the child cannot check the values of the parameters, nor compose the environment,
 * without a file to read.
 */
internal sealed interface SnapshotsOutcome {

    /**
     * The files are written.
     *
     * Each path is null when the run was given nothing of that kind: a run without a
     * configuration has no configuration file, and a run without parameters has none either.
     */
    data class Written(
        /** The file with the configuration, or null when the run was given none. */
        val configuration: Path?,
        /** The file with the parameters, or null when the run was given none. */
        val parameters: Path?,
    ) : SnapshotsOutcome

    /** One of the files could not be written, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : SnapshotsOutcome
}

/** What a start asks of the provider, decided before anything is claimed. */
internal sealed interface ProviderPlan {

    /** The provider is not asked anything: the request named none, or set every key itself. */
    data object Nothing : ProviderPlan

    /** The provider is asked for [keys], the ones the request did not set itself. */
    data class Ask(val keys: List<String>) : ProviderPlan

    /** The reference breaks a rule; the start is refused before the key is claimed. */
    data class Refused(val refusal: ServiceRefusal) : ProviderPlan
}

/** The configuration a run is given and, when a provider took part, where it came from. */
internal class EffectiveConfiguration(val configuration: RunConfiguration, val provenance: RunConfigurationProvenance?)

internal sealed interface EffectiveOutcome {
    data class Resolved(val effective: EffectiveConfiguration) : EffectiveOutcome
    data class Refused(val refusal: ServiceRefusal) : EffectiveOutcome
}

internal sealed interface SnapshotOutcome {

    /** The document was not written, because the run was given nothing to write. */
    data object None : SnapshotOutcome

    /** The snapshot is at [path]. */
    data class Written(val path: Path) : SnapshotOutcome

    /** The snapshot could not be written, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : SnapshotOutcome
}

/**
 * The outcome of writing the snapshot of the CONFIGURATION of a run.
 *
 * It has no "nothing to write" case: the configuration of a run is recorded
 * for every run, and a run that was given nothing is recorded as a run that
 * was given nothing.
 */
internal sealed interface ConfigurationSnapshotOutcome {

    /** The snapshot is at [path]. */
    data class Written(val path: Path) : ConfigurationSnapshotOutcome

    /** The snapshot could not be written, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : ConfigurationSnapshotOutcome
}

