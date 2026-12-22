package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.RunRequest
import dev.rubentxu.pipeline.v2.runtime.PipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.RunPolicy
import dev.rubentxu.pipeline.v2.runtime.RunState
import dev.rubentxu.pipeline.v2.runtime.durable.SagaVerdict
import dev.rubentxu.pipeline.v2.runtime.durable.analyzeCanonicalDurableExecution
import dev.rubentxu.pipeline.v2.application.observation.CompiledObservationQuery
import dev.rubentxu.pipeline.v2.application.observation.ObservationFormat
import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.credentials.executor.SecretMaskingStrictness
import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.RunOutcome
import dev.rubentxu.pipeline.v2.events.SagaTerminal
import dev.rubentxu.pipeline.v2.events.durable.InMemoryEventStore
import dev.rubentxu.pipeline.v2.events.durable.InMemoryOperationJournal
import dev.rubentxu.pipeline.v2.events.durable.InMemoryReplayCursorStore
import dev.rubentxu.pipeline.v2.events.durable.InMemorySagaObligationStore
import dev.rubentxu.pipeline.v2.runtime.durable.RunOwnerId
import dev.rubentxu.pipeline.v2.runtime.durable.OperationJournal
import dev.rubentxu.pipeline.v2.runtime.durable.ReplayCursorStore
import dev.rubentxu.pipeline.v2.domain.durable.DefaultEffectReplayPolicy
import java.nio.file.Files
import java.nio.file.Path

/**
 * The volatile world: a run without `--db`.
 *
 * ## Why this is a world and not a mode
 *
 * the single-runtime-spine storage rule (single runtime spine): the storage choice must not select a
 * different execution algorithm. This branch runs the SAME canonical
 * coordinator as the durable one, with volatile stores; nothing survives the
 * process. The differences live in the wiring below and not in the run.
 *
 * ## Where the two worlds are NOT the same
 *
 * The law is about the ALGORITHM, and the algorithm is shared: both worlds
 * reach [runCanonical] and both bind the same coordinator. Two facts of the
 * request differ on purpose — the credential provider (the pipeline-managed workspace owner: a run with nowhere
 * to look answers `NotConfigured`) and the control root (necessarily, because
 * the two worlds keep their control state in different places).
 *
 * What a world KEEPS and what it NARRATES are not two decisions either: the
 * store is the only difference between them, and the narration is composed the
 * same way in both ([composeNarratingEventStore]).
 *
 * And one route exists ONLY in the durable world: the scripted-frontend form
 * (`runScriptedFrontend`), which the durable branch resolves and this one does
 * not. That asymmetry predates this file; it is written down here because a
 * KDoc that says "the same in both worlds" when it is not is worse than no
 * KDoc at all.
 *
 * ## What is decided here and not in [main]
 *
 * The run id, the correlation id, the owner, the control root and the stores
 * are decided at the CLI boundary, once, and handed to the runtime as facts.
 * A runtime that re-derives them is a runtime that can disagree with the
 * record it is writing.
 */
internal fun runVolatilePipeline(
    config: CliFlags,
    secretPatternRegistry: SecretPatternRegistry,
    compiledQuery: CompiledObservationQuery,
    scriptPath: Path,
    outputProtocol: OutputProtocol,
    telemetry: PipelineTelemetry,
): Int =
    try {
        runVolatilePipelineOwned(config, secretPatternRegistry, compiledQuery, scriptPath, outputProtocol, telemetry)
    } catch (refused: CommandRefused) {
        refused.exit.code
    }

/**
 * The body of a volatile run.
 *
 * ## WHY THE BODY IS SEPARATE FROM ITS ENTRY
 * The helpers both worlds share refuse by THROWING, so that a branch holding resources can give
 * them back before the process ends. The volatile branch holds nothing that outlives the process,
 * so its entry turns the refusal into the exit code the process owner ends with, and the body
 * below never ends the process itself.
 */
private fun runVolatilePipelineOwned(
    config: CliFlags,
    secretPatternRegistry: SecretPatternRegistry,
    compiledQuery: CompiledObservationQuery,
    scriptPath: Path,
    outputProtocol: OutputProtocol,
    telemetry: PipelineTelemetry,
): Int {
    // The configuration of the run, read ONCE from the snapshot the service
    // wrote. It is read HERE, before anything of the run happens, because a
    // snapshot that cannot be read has to refuse the run and not half of it.
    val configuration = RunConfigurationReader.read(config.runConfigPath)

    // the single-runtime-spine storage rule (single runtime spine): storage choice must not select a
    // different execution algorithm. Without --db the run uses the
    // canonical durable coordinator with volatile (in-memory) stores;
    // nothing survives the process.
    // Durable run selection flags are rejected without persistent state.
    if (config.durableRunPolicy != DurableRunPolicy.ReusePriorRun) {
        System.err.println("Error: --resume and --rerun require --db (no durable state exists without a journal database)")
        return CliExit.INVALID_ARGUMENT.code
    }
    val eventStore = composeNarratingEventStore(
        raw = InMemoryEventStore(),
        policy = NarrationPolicy(config.format, config.view, compiledQuery),
        secretPatternRegistry = secretPatternRegistry,
    )
    val definition = readDefinitionSource(scriptPath)
    val controlDirRoot = resolveVolatileControlRoot(config)
    // The PARAMETERS the run was given, read ONCE and BEFORE the compilation and before the
    // identity is published: the script builds its plan from these values while it is
    // evaluated, this same map is what the run validates against the declaration the
    // compilation produces, and it is what the published identity records beside itself.
    val deliveredParameters = RunParameters.delivered(config)
    val identity = establishVolatileIdentity(
        config = config,
        eventStore = eventStore,
        controlDirRoot = controlDirRoot,
        deliveredParameters = deliveredParameters,
    )
    val runId: String = identity.runId
    val compilation = compileScriptForRun(
        eventStore = eventStore,
        runId = runId,
        scriptPath = scriptPath,
        pluginJars = config.pluginJars,
        telemetry = telemetry,
        deliveredParameters = deliveredParameters,
    )

    val clock: dev.rubentxu.pipeline.v2.domain.durable.Clock = SystemClock()
    // The run's source of opaque identifiers, created ONCE beside the clock: the two
    // ambient reads the engine is forbidden to perform on its own are GIVEN to it here,
    // once, and every collaborator downstream mints with these same two.
    val idGenerator: dev.rubentxu.pipeline.v2.domain.IdGenerator = UuidIdGenerator()
    val journal: dev.rubentxu.pipeline.v2.runtime.durable.OperationJournal =
        InMemoryOperationJournal(clock)
    val cursorStore: dev.rubentxu.pipeline.v2.runtime.durable.ReplayCursorStore =
        InMemoryReplayCursorStore(clock)

    val compiledPipeline = compilation.pipelineSpec?.let { spec ->
        compileOrRefuse(
            spec = spec,
            sourcePath = scriptPath.toString(),
            sourceContent = definition.content,
        )
    }

    // The PARAMETERS of the run: checked against the declaration the compilation just
    // produced, and carried by the run so a step can read the effective value. The check
    // is HERE because this is the first moment the product knows what the script declares.
    val runParameters = RunParameters.effective(deliveredParameters, compiledPipeline)

    // The recoverable reference is published HERE, once the admission has concluded —
    // the same order the durable world keeps. Over a shared control root this identity
    // is the one a later durable `--resume` selects, so a candidate the declaration
    // refuses must not publish over the run that was admitted before it. A script that
    // produced no pipeline never reached an admission, so it publishes nothing either.
    if (compiledPipeline != null) {
        RunIdDirectory(controlDirRoot.resolve("last-run"))
            .record(definition.definitionId, RunId(runId), identity.correlationId)
    }

    // The seams of this run, in the ONE order every run uses. The order is written down in
    // the contract (composeRunSeams) and not here, so that this branch and the durable one
    // cannot answer the operator differently about a single run.
    //
    // the default `pipeline run <script>` (in-memory) branch composes
    // the SAME credential injection stack as the durable branch, through the SAME
    // function. The default path is the temp in-memory control dir's sibling;
    // PIPELINE_CREDENTIALS_STORE env overrides, exactly like the durable path.
    //
    // The PROVIDER this seam also opens is deliberately NOT handed to the run
    // (the pipeline-managed workspace owner, below): a run with no store has nowhere to look, and a run that
    // does have one does not need the provider on the in-memory path.
    // The same question, the same answer: a run that declares no credential binding
    // does not open the store, so it is never asked for a passphrase.
    //
    // THE BRANCH THAT PERSISTS NOTHING ASKS FOR THE ADVISORY POSTURE. Nothing it produces
    // outlives the process, so a secret it cannot mask is not written to disk; the operator
    // is told, exactly as before. The operator may ask for the strict posture here too with
    // PIPELINE_CREDENTIALS_MASKING=required.
    val seams = composeRunSeams(
        credentials = { composeCredentialSeam(secretPatternRegistry, clock, compilation.pipelineSpec, SecretMaskingStrictness.ADVISORY, config.brokerDir()) },
        // compose registry BEFORE the gate so contributed keys are eligible.
        // the admission happens inside ONE function, so the in-memory and
        // durable branches cannot admit differently. S6/G's "one resolution for the whole run" now
        // also covers the decision about WHICH artifacts are allowed to resolve at all.
        // The refusal travels as a value, in BOTH worlds: the volatile branch owns nothing that
        // outlives the process, so its entry turns the refusal into the exit code, and the durable
        // branch owns a lease and an event store and gives them back before it ends. A refusal that
        // ended the process HERE would skip the branch's own `finally`, and what that finally
        // releases is the output observer — a thread. So the rule is the same everywhere: a refusal
        // UNWINDS, and the place that owns the process ends it.
        admission = { admitPluginsForRun(config, controlDirRoot, telemetry, clock) },
        // the workspace decision rule / the workspace origin rule clause 3.1 + the typed-owner decision: the workspace origin is decided
        // ONCE, here at the boundary. Both facts cross into the runtime — the shared
        // directory and its owner — because a runtime that receives only the root
        // re-derives ownership and lets `deleteDir` erase a user's project under the
        // local-first default. `--isolated` keeps the historical PipelineK scratch;
        // `--workspace <path>` stays authoritative.
        workspaceTransport = { WorkspaceIntent.resolveRuntimeTransport(config, Path.of("").toAbsolutePath().normalize(), controlDirRoot) },
        // the process output of a step lives in the Output Plane, not on the event spine,
        // so the event sink above never saw it. This observer follows the plane while the run is in
        // flight, which is what makes a build's progress visible while the build runs. It is
        // started BEFORE the pipeline (there is nothing to observe until a step produces bytes) and
        // closed after it returns, so the last committed bytes are flushed.
        outputObserver = { startLiveOutputObserver(runId, controlDirRoot, config.format) },
    )
    val credentialSeam = seams.credentials
    val composition = seams.composition
    val composedStepRegistry = composition.steps
    // The eligibility of THIS pipeline is a decision about the pipeline, not about the
    // seams: it is taken on the registry the admission produced, and the refusal it may
    // produce happens inside the block below, where the observer is already closed.
    val nonCanonicalSteps = compiledPipeline
        ?.analyzeCanonicalDurableExecution(composedStepRegistry).orEmpty()
    val workspaceTransport = seams.workspaceTransport
    val outputObserver = seams.outputObserver

    val runOutcome: RunOutcome? = try {
        val pipeline = compiledPipeline
        if (pipeline == null) {
            // No pipeline to run: either the script did not compile, or it compiled
            // and produced no PipelineSpec. Both are refusals, and ONE function
            // answers them, so the durable world cannot answer them differently
            // (see absentPipelineOutcome).
            //
            // The check comes FIRST on purpose. If the script failed to compile there
            // is no compiled pipeline to run; jumping to the canonical run would NPE
            // on `!!`. That regression came in with the per-step canonical gate
            // (v0.33.1 P2 corpus-closure), which left the compile-failure branch
            // inside `else -> compileOutcome`, where it only fires when
            // nonCanonicalSteps is non-empty OR pipelineSpec is non-null. A script
            // that failed to compile has no spec, so it reaches this branch too.
            absentPipelineOutcome(compilation)
        } else if (nonCanonicalSteps.isEmpty()) {
            runCanonical(
                RunRequest(
                    pipeline = pipeline,
                    runId = RunId(runId),
                    state = RunState(
                        journal = journal,
                        cursorStore = cursorStore,
                        eventSink = eventStore,
                        // P6: the Saga seam does NOT depend on `--db`. This branch binds the
                        // VOLATILE store, so the capabilities are the same ones the durable
                        // branch exposes and the SAME script behaves the same in both worlds.
                        // What changes is the DURABILITY of the promise, not the algorithm:
                        // nothing survives the process here, exactly like the journal and the
                        // event log of this branch.
                        //
                        // Before this binding, this branch bound NO saga store at all, so the
                        // Saga capabilities were never exposed and a script that declares them
                        // was refused at admission — the same script behaving differently with
                        // and without `--db`, which is the contradiction the single-runtime-spine storage rule forbids.
                        //
                        // The epoch is 0 because a volatile run has no lease: there is no
                        // takeover to fence against, and one writer owns the run for as long as
                        // the process lives.
                        sagaBinding = dev.rubentxu.pipeline.v2.runtime.durable.SagaCompensationBinding(
                            store = InMemorySagaObligationStore(),
                            leaseEpoch = 0,
                        ),
                    ),
                    policy = RunPolicy(
                        clock = clock,
                        idGenerator = idGenerator,
                        effectReplayPolicy = DefaultEffectReplayPolicy(),
                        controlDirRoot = controlDirRoot,
                        sandboxProfile = config.sandboxProfile,
                        // the workspace decision rule / the workspace origin rule clause 3.1: the CLI default is local-first. The
                        // workspace origin is decided once, here at the boundary, and BOTH
                        // facts cross into the runtime: the shared directory and its owner.
                        // `--isolated` preserves the historical PipelineK-managed scratch;
                        // `--workspace <path>` stays authoritative.
                        workspace = workspaceTransport,
                        // NO credentialProvider on this path, deliberately. It composes
                        // with an in-memory journal and receives no store, so the seam takes
                        // its default: a source that refuses every lookup with
                        // `NotConfigured`. That is the honest answer for a run that has
                        // nowhere to look, and it is the same answer the durable path gives
                        // when the operator configured no store. Passing a provider here
                        // would mean opening a secret store for a path that has no use for
                        // one.
                        credentialProvider = null,
                        withCredentialsExecutor = credentialSeam.executor,
                        // this path composes its own coordinator and had the same
                        // omission as the durable one. `--allow-network` is a per-RUN
                        // permission; a run whose flag is ignored is a run where the
                        // operator believes they opened the network and did not.
                        allowNetwork = config.allowNetwork,
                        secretPatternRegistry = secretPatternRegistry,
                        // The configuration of the run, read ONCE from the snapshot and
                        // validated with the same rules the service applied. A snapshot that
                        // cannot be read, or that breaks a rule, refuses the run before it
                        // starts.
                        configuration = configuration,
                        // The parameters the run was started with, so a step can read
                        // the effective value of a declared one.
                        parameters = runParameters,
                    ),
                    // S6/G: the frozen composition, not a step registry plus a classloader.
                    // There is no path here that can reach a registry without a directive registry
                    // having been resolved under the same loader.
                    composition = composition,
                    // The live tracing seam. It travels with the REQUEST and not with the
                    // durable state: observation is not state, and a state that could be
                    // resumed must not carry a live observer of a process that is long gone.
                    telemetry = telemetry,
                ),
            )
        } else {
            // Fail-closed: non-canonical pipelines are not supported by the canonical bridge.
            // Same gate, and the SAME refusal, as the durable path (STEP SEMANTICS: fail-closed
            // on every run path). The refusal is stated once, in refuseNonCanonicalExecution,
            // so the two worlds cannot drift into answering the same question differently.
            refuseNonCanonicalExecution(nonCanonicalSteps)
        }
    } finally {
        // The observer stops here, not before: everything the pipeline committed is already in
        // the plane, and stopping first would drop the final frames of the last step. `finally`
        // rather than a plain call so a throwing pipeline still releases the thread.
        outputObserver.close()
    }

    val events = eventStore.eventsFor(runId).toList()
    // human text was already streamed live by ConsolePrintingEventSink.
    // Only the machine formats still need a document at the end.
    if (config.format != ObservationFormat.TEXT) {
        writeEventDocument(
            events = events,
            view = config.view,
            format = config.format,
            query = compiledQuery,
            protocol = outputProtocol,
        )
    }
    val exit = runExit(runOutcome, events.lastOrNull(), err = System.err)
    // The receipt is the run's own account of itself, written HERE: the observer has closed,
    // so the bytes it publishes are the bytes the plane committed. A failure to write it is
    // announced and does not change the exit the run earned.
    RunReceipt.publishWhenRequested(config.receiptPath, controlDirRoot, runId, events, exit.code)
    // P6: the Saga verdict travels in BOTH worlds. A Saga can now run without
    // `--db` —the volatile store is bound exactly like the durable one—, so the
    // run has to SAY what happened to it, exactly as the durable path says. A
    // Saga that settled without saying so is a Saga the operator cannot see,
    // and "the run was green" is not a substitute for "the Saga was settled".
    SagaVerdict.verdicts(events.filterIsInstance<SagaTerminal>()).forEach { System.err.println(it) }
    return exit.code
}

/**
 * The identity a volatile run publishes: which run it is, which correlation it
 * answers to, and who owns it.
 *
 * The owner here is SYNTHETIC — a CLI pid plus a uuid — because a volatile run
 * has no lease: there is no takeover to fence against, and one writer owns the
 * run for as long as the process lives. With no lease to confirm it, the
 * minimum data is persisted before the identity is published instead: the
 * values the run was started with are recorded under the fresh identity
 * first, so a control root shared with the durable world never holds a
 * published run that carries no recorded parameters. The publication itself
 * waits for the admission of those values, as it does in the durable world:
 * the caller publishes the identity only once the declaration has accepted
 * them, so a refused candidate never becomes the recoverable run.
 */
private data class VolatileRunIdentity(
    val runId: String,
    val correlationId: CorrelationId,
    val ownerId: RunOwnerId,
)

private fun establishVolatileIdentity(
    config: CliFlags,
    eventStore: dev.rubentxu.pipeline.v2.events.EventSink,
    controlDirRoot: Path,
    deliveredParameters: Map<String, String>,
): VolatileRunIdentity {
    val fresh = UuidRunIdGenerator().next()
    // build the correlationId once here at
    // the CLI boundary so both the durable last-run record and the
    // in-memory RunCorrelated event share the same token.
    val correlationId: CorrelationId = config.correlationId?.let { CorrelationId(it) }
        ?: UuidCorrelationIdGenerator().next()
    // The values first, the identity after admission: a crash between the
    // writes leaves a record no run points at, never a published run without
    // them, and the caller publishes the identity only once the declaration
    // has admitted the values.
    RunInputsCarrier.record(controlDirRoot, fresh.value, deliveredParameters)
    val runId: String = fresh.value
    // emit the RunCorrelated event on the
    // event sink so a consumer can join durable state to the
    // external correlationId. We emit after the rest of the run is wired
    // (so the event is observed in the same order as it would be in the
    // durable branch: lease -> RunCorrelated -> RunStarted).
    // We also emit the LaunchReceipt on stdout for the consumer.
    // For the in-memory branch the owner is a synthetic CLI pid +
    // uuid; for the durable branch the lease-acquired owner is
    // used (see below).
    val syntheticOwner: RunOwnerId = requireNotNull(
        RunOwnerId.of(
            "cli-inmem-" + ProcessHandle.current().pid() + "-" +
                java.util.UUID.randomUUID().toString().take(8),
        ),
    )
    // The stashes the run was started with are placed before its receipt is printed: a
    // caller that reads the receipt knows they are in place.
    importStashesForRun(config, controlDirRoot, runId)
    // emit the RunCorrelated event and
    // the LaunchReceipt. The receipt is durable machine-readable
    // metadata, not a human message; in TEXT view it goes to
    // stderr so the human console is not polluted. In JSON/JSONL
    // view it is the first stdout line so a machine consumer can
    // join the receipt to the event stream by line index.
    emitCorrelationAndReceipt(
        eventStore = eventStore,
        runId = RunId(runId),
        correlationId = correlationId,
        ownerId = syntheticOwner,
        startedAtMs = System.currentTimeMillis(),
        controlDir = controlDirRoot,
        format = config.format,
    )
    return VolatileRunIdentity(runId = runId, correlationId = correlationId, ownerId = syntheticOwner)
}

/**
 * Where a volatile run writes its control state.
 *
 * `--control-root` is honoured HERE TOO, and it used not to be. The flag is parsed and
 * validated in the durable branch and was silently ignored in this one, which
 * hard-coded a fresh temp directory per run. That made the flag mean two different
 * things depending on whether `--db` was present, and it made the Output Plane
 * unreachable from the CLI on the DEFAULT path: `pipeline console --control-dir X`
 * could not be pointed at a run that had not been given a database.
 *
 * That is not a cosmetic inconsistency. M1 moved process output into the plane
 * (the addressed-output rule D2/D3), so "where the plane is written" IS the product question, and a flag
 * that answers it only on one of two execution paths is a flag that cannot be relied on
 * to observe the default one. The default is unchanged: with no `--control-root`, this
 * still creates a private temp directory.
 */
private fun resolveVolatileControlRoot(config: CliFlags): Path =
    if (config.controlRoot != null) {
        try {
            validateControlRoot(config.controlRoot)
        } catch (e: IllegalArgumentException) {
            System.err.println("Error: ${e.message}")
            throw CommandRefused(CliExit.InvalidArgument(message = e.message ?: "the control root is not usable"))
        }
    } else {
        Files.createTempDirectory("pipelinek-inmem-run")
    }

