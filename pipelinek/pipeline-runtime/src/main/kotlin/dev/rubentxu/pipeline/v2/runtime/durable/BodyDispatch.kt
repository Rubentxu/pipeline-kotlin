package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialLeaseAdmission
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeCleanup
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.LeaseAdmission
import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.ContextOverlay
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DurableOperation
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationInput
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.step.BodyPolicyResolution
import dev.rubentxu.pipeline.v2.domain.step.BodyPolicyResolver
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The body of a body-bearing Step: its declared policy, its projection, its credential
 * preamble and its child loop — one owner, so the dispatch spine does not route bodies.
 *
 * What moved here is the body's own shape, not the dispatch ORDER: which policy family a
 * Step's declaration resolves to, which projection the body carries, whether a credential
 * lease is acquired before any child runs and released after every path, and how children
 * are iterated. Those decisions belong to the body. The engine keeps the recursion that
 * makes a Step happen and hands this class the ONE re-entry seam ([BodyChildDispatcher])
 * through which a child walks the canonical spine again — the same seam
 * [BodyExecutionEngine] already declares for exactly this purpose, so no second dispatch
 * boundary and no second decision site is created: the children re-enter the engine
 * through the same reference every other path uses.
 *
 * The journal order, the retry/recovery semantics and the credential cleanup are this
 * class's invariants, inherited verbatim from the shape they moved out of:
 * the lease is released on EVERY path and its typed outcome is folded with the body's
 * outcome; a refused lease returns BEFORE any child is dispatched.
 */
internal class BodyDispatch(
    private val bodyPolicyResolver: BodyPolicyResolver,
    private val bodyExecutionEngine: BodyExecutionEngine,
    private val bodyInvokerAdapter: BodyInvokerAdapter,
    // ADMISION: the lease of the credentials is decided by its owner, and the body dispatch only
    // observes whether it was admitted. The port itself is not the dispatch's business.
    private val leaseAdmission: CredentialLeaseAdmission,
    journal: OperationJournal,
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val toolProvider: dev.rubentxu.pipeline.v2.domain.tool.ToolProvider =
        configuredToolProvider(),
    private val environmentProvider: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentProvider =
        dev.rubentxu.pipeline.v2.runtime.durable.environment.configuredEnvironmentProvider(),
) {
    // The one owner of the journal row identity, shared with the engine's own writes.
    private val invocationRecord = DurableInvocationRecord(journal)

    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    suspend fun dispatchBody(
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        stageShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        // the ONE re-entry reference: a child dispatched here walks the canonical
        // spine again through exactly this call site, the same one every other body
        // path uses.
        reentry: BodyChildDispatcher,
    ): StepOutcome {
        // B10/W1c: the body family is decided by its DECLARED policy, resolved from the
        // registry BEFORE any effect. No switch on the Step identity and no per-Step case: an
        // unknown, incoherent or unsupported declaration is a typed ENGINE rejection
        // with zero children launched.
        val policy = when (val resolution = bodyPolicyResolver.resolve(block.pluginStepId)) {
            is BodyPolicyResolution.Rejected -> return StepOutcome.Failure(
                PipelineFailure(
                    FailureKind.ENGINE,
                    "body execution policy rejected for '${block.pluginStepId.value}': ${resolution.reason}",
                ),
            )
            is BodyPolicyResolution.Resolved -> resolution.policy
        }
        val projection = try {
            block.projectBodyExecution(policy, stageShOptions)
        } catch (error: IllegalArgumentException) {
            // Platform-level decode guard (e.g. InvalidPathException on a malformed path);
            // the typed decoders above report expected invalid input as a value.
            BodyExecutionProjection.InvalidInput(error.message ?: "invalid body input")
        }
        // no parent capture, no restore — the scope is the caller's value and stays it.
        val scopeInBody = spanScope
        // The FOLD is the scope's own outcome rule: the children run in the caller's
        // context and the fold decides what the scope's outcome IS. It is kept aside
        // because it applies AFTER the body has run, to the outcome the body produced.
        val fold = when (projection) {
            // reworked by W1d: the credential lease is a body
            // PREAMBLE, not a path of its own. Acquisition is an effectful preamble and the
            // body then re-enters the engine through the same child loop every other block
            // Step uses. Routed BY POLICY, never by Step name, and never dispatched as an
            // empty shell.
            is BodyExecutionProjection.ToolActivation -> return executeToolActivatedBody(
                requirements = projection.requirements,
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stageShOptions = stageShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = scopeInBody,
                reentry = reentry,
            )
            is BodyExecutionProjection.EnvironmentActivation -> return executeEnvironmentActivatedBody(
                reference = projection.reference,
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stageShOptions = stageShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = scopeInBody,
                reentry = reentry,
            )
            is BodyExecutionProjection.CredentialLease -> return executeCredentialLeasedBody(
                bindings = projection.bindings,
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stageShOptions = stageShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = scopeInBody,
                reentry = reentry,
            )
            is BodyExecutionProjection.InvalidInput -> return StepOutcome.Failure(
                PipelineFailure(
                    dev.rubentxu.pipeline.v2.domain.FailureKind.SCHEMA,
                    "${block.pluginStepId.value}: ${projection.detail}",
                ),
            )
            is BodyExecutionProjection.Unimplemented -> return StepOutcome.Failure(
                PipelineFailure(
                    FailureKind.ENGINE,
                    "body execution shape '${projection.shape}' is declared by " +
                        "'${block.pluginStepId.value}' but not implemented by this engine",
                ),
            )
            is BodyExecutionProjection.Folding -> projection
            is BodyExecutionProjection.Scope -> null
        }
        // A folding body runs in the caller's own context: the fold changes what the
        // scope's outcome IS, not what the children inherit.
        val scope = fold?.let { BlockShellScope.None }
            ?: (projection as BodyExecutionProjection.Scope).scope
        val projected = bodyExecutionEngine.projectScope(
            scope, block, runId, stageIndex, stepIndex, stageShOptions, scopeInBody.ambient,
        )

        // B11 / W2: bind the body-reentry seam by registering the body with the adapter.
        // The runner closure re-enters the canonical shared body loop (`invokeBodyChildren`)
        // so any future block-step handler that declares `BODY_INVOKER_CAPABILITY` can
        // execute its body through the engine exactly as the canonical loop does today.
        // The canonical loop below still drives production execution — the seam is
        // dormant until a registry-driven handler invokes it. The single
        // shared body-child iteration site stays inside `invokeBodyChildren`; this
        // adapter NEVER iterates body children itself.
        //
        // (Phase 1b, 2026-09-18): the runner now also applies the
        // [BodyInvocationContext] it receives to the canonical body execution.
        // `context.attempt?.index` projects onto the per-attempt deterministic
        // bodyPath segment (mirroring the inline retry loop's BlockSegment
        // construction), `context.patch` is projected onto the canonical
        // ExecutionContext through the pure derivation, and `context.decorator`
        // is preserved forward as a runtime fact. Today the canonical
        // coordinator's inline loop still drives production execution directly
        // through `invokeBodyChildren` (no BodyInvoker caller); the seam becomes
        // the engine-internal carrier for any future engine that dispatches
        // the body through `BodyInvoker.invoke`. The single shared body-child
        // iteration site stays inside `invokeBodyChildren`; this adapter NEVER
        // iterates body children itself.
        // The scoped-body execution (reentry binding,
        // engine delegation or inline loops, and the bracketed bookends) lives in
        // BodyExecutionEngine; this class composes it with the projected
        // scope decided above. The credential-lease path composes through
        // [executeCredentialLeasedBody] (this class's own method).
        val bodyOutcome = bodyExecutionEngine.executeScope3b(
            scope = scope,
            block = block,
            runId = runId,
            stageName = stageName,
            stageIndex = stageIndex,
            stepIndex = stepIndex,
            childShOptions = projected.shOptions,
            parentBodyPath = parentBodyPath,
            spanScope = scopeInBody,
            dispatcher = reentry,
            bodyInvokerAdapter = bodyInvokerAdapter,
        )
        // A scope WITHOUT a fold reports the body's own outcome. A scope WITH one
        // reports the outcome the fold derives, and publishes what it saw.
        if (fold == null) return bodyOutcome
        return publishFold(fold, bodyOutcome, runId, stageName)
    }

    /**
     * Applies the scope's fold to the outcome its body produced and publishes what
     * the fold observed.
     *
     * The ORDER is contract: the fold is applied FIRST, so the scope's outcome is
     * the folded one, and the publications follow in the order the fold declared
     * them. A publication that happened before the fold would describe the body's
     * outcome rather than the scope's.
     *
     * The publications carry the injected CLOCK and a fresh event id: the fold is
     * a pure rule and knows neither, and an instant read from `Instant.now()` here
     * would put a second clock in the durable path.
     */
    private fun publishFold(
        fold: BodyExecutionProjection.Folding,
        bodyOutcome: StepOutcome,
        runId: RunId,
        stageName: String,
    ): StepOutcome {
        val result = BodyOutcomeFolder.fold(fold.fold, fold.contract, bodyOutcome)
        result.emissions.forEach { emission ->
            when (emission) {
                is BodyFoldEmission.CaughtFailure -> eventSink.append(
                    dev.rubentxu.pipeline.v2.events.CatchErrorTriggered(
                        eventId = idGenerator.next(),
                        runId = runId.value,
                        sequence = 0L,
                        occurredAt = clock.now(),
                        stageName = stageName,
                        buildResult = emission.buildResult,
                        stageResult = emission.stageResult,
                        message = emission.message,
                    ),
                )
                is BodyFoldEmission.StageDegraded -> eventSink.append(
                    dev.rubentxu.pipeline.v2.events.StageMarkedUnstable(
                        eventId = idGenerator.next(),
                        runId = runId.value,
                        sequence = 0L,
                        occurredAt = clock.now(),
                        stageName = stageName,
                        message = emission.message,
                    ),
                )
            }
        }
        return result.outcome
    }

    /**
     * The ONE body-child invocation loop (B10 / W1d).
     *
     * Every body-bearing Step re-enters the engine here: a plain scope, a retry attempt and
     * a credential lease all dispatch their children through this function, keyed by the
     * length-prefixed bodyPath (exactly-once). Before W1d there were THREE copies of
     * this loop — one beside the body dispatch, one in the retry-aware path and one in the
     * credential path — and each copy was a place where a block Step could acquire execution
     * semantics the shared engine did not know about.
     *
     * Semantics: children run in declaration order under [childShOptions] and
     * [executionContext]; the first Failure or Unstable stops the body and is returned;
     * otherwise the body outcome is [StepOutcome.Success].
     */
    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    private suspend fun invokeBodyChildren(
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        childShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        reentry: BodyChildDispatcher,
        leaseBindings: List<CredentialBindingSpec> = emptyList(),
    ): StepOutcome = bodyExecutionEngine.invokeBodyChildren(
        block = block,
        runId = runId,
        stageName = stageName,
        stageIndex = stageIndex,
        stepIndex = stepIndex,
        childShOptions = childShOptions,
        parentBodyPath = parentBodyPath,
        spanScope = spanScope,
        leaseBindings = leaseBindings,
        dispatcher = reentry,
    )

    /**
     * reworked by W1d — a credential lease as a body PREAMBLE.
     *
     * The acquisition is an effectful preamble that yields an environment overlay; the body
     * itself re-enters the engine through [invokeBodyChildren], the same loop every other
     * block Step uses. Release ALWAYS runs — it is the `finally` of the same attempt that
     * dispatches the body, so it also runs when a child fails — and its typed outcome is
     * folded with the body's outcome by [mergeBodyAndCleanup], a total pure function of two
     * values.
     *
     * Fail-closed: a [LeaseAdmission.Refused] lease returns BEFORE any child is dispatched, so
     * a lease that cannot be acquired never runs its body. The bindings were already decoded
     * by the pure projection (`decodeCredentialBindings`), so a malformed payload never
     * reaches this function.
     *
     * The env overlay reaches children as an immutable derived value: the caller's
     * execution context is not mutated and needs no restore.
     */
    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    private suspend fun executeCredentialLeasedBody(
        bindings: List<CredentialBindingSpec>,
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        stageShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        reentry: BodyChildDispatcher,
    ): StepOutcome {
        // observability fix: an admission failure here is a REAL observable
        // outcome, not a silent one. Before any StepStarted exists for the leased body,
        // the failure MUST surface as a typed StepFailed event — otherwise external
        // observers see StageStarted -> RunFinished(failure) with empty diagnostics and
        // no way to know the credential lease was rejected.
        // ADMISSION: the owner of the lease decision says whether the lease was admitted and,
        // when it was refused, says the KIND of the refusal and its sentence ONCE. The body
        // dispatch reports that sentence; it does not build it, and it never asks twice for the
        // same one.
        val leased = when (val admission = leaseAdmission.admit(bindings, runId)) {
            is LeaseAdmission.Acquired -> admission.scope
            is LeaseAdmission.Refused -> {
                emitCredentialLeaseAdmissionFailure(
                    runId = runId, stageIndex = stageIndex, stepIndex = stepIndex,
                    stepName = "${block.pluginStepId.value}", stepType = "withcredentials",
                    failureKind = admission.failureKind,
                    message = admission.message,
                )
                return StepOutcome.Failure(
                    PipelineFailure(admission.failureKind, admission.message),
                )
            }
        }
        val childScope = spanScope.withAmbient(
            spanScope.ambient.pushed(
                ContextOverlay.Environment(
                    dev.rubentxu.pipeline.v2.domain.EnvironmentSpec(
                        leased.env.mapValues { (_, handle) -> handle.borrow { bytes -> String(bytes, Charsets.UTF_8) } },
                    ),
                ),
            ),
        )
        val childShOptions = stageShOptions.copy(env = stageShOptions.env + leased.env)
        // The lease is released on EVERY path (success, typed failure, or an exception out of
        // the body). `cleanup` is a `val` assigned in `finally`: it cannot be read before it
        // holds the real outcome, so there is no default value standing in for a fact the
        // engine has not observed yet. The SEAM is `AcquiredCredentialScope.close()`, which is
        // idempotent and cannot throw: it maps a wipe failure to CredentialScopeCleanup.Failed.
        // `WithCredentialsExecutor.BoundCredentials.close()` underneath it DOES throw, by design,
        // and this is why the seam absorbs it rather than letting it replace the body's outcome.
        val cleanup: CredentialScopeCleanup
        val bodyOutcome = try {
            invokeBodyChildren(
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                childShOptions = childShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = childScope,
                reentry = reentry,
                leaseBindings = bindings,
            )
        } finally {
            cleanup = leased.close()
        }
        return mergeBodyAndCleanup(bodyOutcome, cleanup)
    }

    /**
     * A tool activation as a body PREAMBLE, the same shape as a credential lease.
     *
     * Each requirement is acquired from the local provider before any child
     * runs; a refusal returns before dispatch with the reason named, and a
     * composition that cannot be decided does the same. On success the
     * children run under options derived from the stage's own — the parent
     * value is copied, never mutated, so siblings and the caller keep the
     * environment they had — and the context they receive records only the
     * releases, never the paths. Every acquired handle is closed when the
     * scope ends, on success, on failure and on cancellation alike: the
     * close is the `finally` of the same attempt that ran the body.
     */
    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    private suspend fun executeToolActivatedBody(
        requirements: List<dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement>,
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        stageShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        reentry: BodyChildDispatcher,
    ): StepOutcome {
        val handles = mutableListOf<dev.rubentxu.pipeline.v2.domain.tool.ToolHandle>()
        try {
            for (requirement in requirements) {
                when (val acquisition = toolProvider.acquire(requirement)) {
                    is dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition.Acquired ->
                        handles.add(acquisition.handle)
                    is dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition.Refused ->
                        return refuseToolActivation(
                            block, runId, stageIndex, stepIndex, acquisition.reason,
                        )
                }
            }
            val materializations = handles.map { it.materialization }
            val parentPath = stageShOptions.env["PATH"]?.materialize() ?: System.getenv("PATH")
            val composed = when (
                val composition = dev.rubentxu.pipeline.v2.domain.tool.composeToolEnvironment(
                    parentPath,
                    materializations,
                )
            ) {
                is dev.rubentxu.pipeline.v2.domain.tool.ToolComposition.Composed -> composition
                is dev.rubentxu.pipeline.v2.domain.tool.ToolComposition.Refused ->
                    return refuseToolActivation(block, runId, stageIndex, stepIndex, composition.reason)
            }
            val childContext = when (
                val derived = dev.rubentxu.pipeline.v2.domain.step.deriveChildExecutionContext(
                    parent = spanScope.ambient,
                    projection = dev.rubentxu.pipeline.v2.domain.step.BodyContextProjection.ToolActivation,
                    runtime = dev.rubentxu.pipeline.v2.domain.step.BodyRuntimeValue.ToolValue(
                        materializations,
                    ),
                )
            ) {
                is dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation.Derived -> derived.context
                is dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation.Rejected ->
                    return refuseToolActivation(
                        block,
                        runId,
                        stageIndex,
                        stepIndex,
                        dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal.InvalidDescriptor(
                            requirements.first(),
                            "the activation could not be projected: ${derived.reason}",
                        ),
                    )
            }
            val childShOptions = stageShOptions.copy(
                env = stageShOptions.env + composed.environment.mapValues {
                    dev.rubentxu.pipeline.v2.domain.SecretHandle.plain(it.value)
                },
                sandbox = stageShOptions.sandbox.copy(
                    pathKeep = stageShOptions.sandbox.pathKeep + toolPathKeep(materializations),
                ),
            )
            return invokeBodyChildren(
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                childShOptions = childShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = spanScope.withAmbient(childContext),
                reentry = reentry,
            )
        } finally {
            handles.forEach { it.close() }
        }
    }

    /**
     * A reusable environment activation as a body PREAMBLE, composing the
     * tool and credential preambles under one rule.
     *
     * The reference is resolved first — a lookup that acquires nothing — and
     * the definition is checked on its own before anything is acquired, so a
     * definition that contradicts itself refuses without leasing a secret or
     * activating a tool. The definition the first entry resolves is journaled
     * by its pinned identity before anything is acquired, and a later entry
     * resolves that identity instead of the declared reference, so a catalogue
     * that moved cannot silently change the environment a resumed run
     * continues with; a pinned identity no provider can answer refuses the
     * scope by name instead. Tools are acquired next and composed over the
     * parent; only then are the credentials leased, so a tool refusal never
     * opens the store. Release runs in the reverse order of acquisition on
     * every path out of the scope: the credential lease closes first, then
     * the tool handles, when the body succeeded, failed or was cancelled.
     * The credential cleanup outcome folds with the body's outcome exactly
     * as a plain credential lease does; tool handles close without failing
     * the scope, by their own contract.
     *
     * The children launch under options derived from the stage's own — the
     * parent value is copied, never mutated — so a nested activation shadows
     * the outer one name by name and siblings cannot observe one another.
     * The context they receive records identities only.
     */
    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    private suspend fun executeEnvironmentActivatedBody(
        reference: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference,
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        stageShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        reentry: BodyChildDispatcher,
    ): StepOutcome {
        val pinOperationId = environmentPinOperationId(runId, stageIndex, stepIndex, parentBodyPath)
        val recordedPin = invocationRecord.read(pinOperationId)
        val effectiveReference = when (val entry = environmentEntryHead(recordedPin, reference)) {
            is EnvironmentEntryHead.Resolved -> entry.effectiveReference
            is EnvironmentEntryHead.Unreadable ->
                return refuseEnvironmentActivation(block, runId, stageIndex, stepIndex, entry.refusal)
        }
        val definition = when (val resolution = environmentProvider.resolve(effectiveReference)) {
            is dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution.Resolved ->
                resolution.definition
            is dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution.Refused ->
                return refuseEnvironmentActivation(block, runId, stageIndex, stepIndex, resolution.reason)
        }
        when (val preflight = dev.rubentxu.pipeline.v2.domain.environment.composeReusableEnvironment(
            parentPath = null,
            definition = definition,
            materializations = emptyList(),
        )) {
            is dev.rubentxu.pipeline.v2.domain.environment.EnvironmentComposition.Composed -> Unit
            is dev.rubentxu.pipeline.v2.domain.environment.EnvironmentComposition.Refused ->
                return refuseEnvironmentActivation(block, runId, stageIndex, stepIndex, preflight.reason)
        }
        ensureEnvironmentPin(recordedPin, pinOperationId, block, runId, definition)?.let { refusal ->
            return refuseEnvironmentActivation(block, runId, stageIndex, stepIndex, refusal)
        }
        val handles = mutableListOf<dev.rubentxu.pipeline.v2.domain.tool.ToolHandle>()
        try {
            acquireEnvironmentTools(definition, handles)?.let { refusal ->
                return refuseEnvironmentActivation(block, runId, stageIndex, stepIndex, refusal)
            }
            val materializations = handles.map { it.materialization }
            val parentPath = stageShOptions.env["PATH"]?.materialize() ?: System.getenv("PATH")
            val composed = when (
                val composition = dev.rubentxu.pipeline.v2.domain.environment.composeReusableEnvironment(
                    parentPath = parentPath,
                    definition = definition,
                    materializations = materializations,
                )
            ) {
                is dev.rubentxu.pipeline.v2.domain.environment.EnvironmentComposition.Composed -> composition
                is dev.rubentxu.pipeline.v2.domain.environment.EnvironmentComposition.Refused ->
                    return refuseEnvironmentActivation(block, runId, stageIndex, stepIndex, composition.reason)
            }
            val leased = if (definition.credentials.isEmpty()) {
                null
            } else {
                when (val admission = leaseAdmission.admit(definition.credentials, runId)) {
                    is LeaseAdmission.Acquired -> admission.scope
                    is LeaseAdmission.Refused -> {
                        emitCredentialLeaseAdmissionFailure(
                            runId = runId, stageIndex = stageIndex, stepIndex = stepIndex,
                            stepName = "${block.pluginStepId.value}", stepType = "withEnvironment",
                            failureKind = admission.failureKind,
                            message = admission.message,
                        )
                        return StepOutcome.Failure(
                            PipelineFailure(admission.failureKind, admission.message),
                        )
                    }
                }
            }
            val cleanup: CredentialScopeCleanup
            val bodyOutcome = try {
                val childContext = when (
                    val derived = dev.rubentxu.pipeline.v2.domain.step.deriveChildExecutionContext(
                        parent = spanScope.ambient,
                        projection = dev.rubentxu.pipeline.v2.domain.step.BodyContextProjection.EnvironmentActivation,
                        runtime = dev.rubentxu.pipeline.v2.domain.step.BodyRuntimeValue.EnvironmentActivationValue(
                            name = definition.name,
                            revision = definition.revision,
                            lock = definition.lockDigest(),
                            materializations = materializations,
                            credentials = leased?.credentials
                                ?: definition.credentials.map { it.credentialsId },
                        ),
                    )
                ) {
                    is dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation.Derived -> derived.context
                    is dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation.Rejected ->
                        return refuseEnvironmentActivation(
                            block,
                            runId,
                            stageIndex,
                            stepIndex,
                            dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal.InvalidDefinition(
                                "the activation could not be projected: ${derived.reason}",
                            ),
                        )
                }
                val childShOptions = stageShOptions.copy(
                    env = stageShOptions.env +
                        composed.environment.mapValues {
                            dev.rubentxu.pipeline.v2.domain.SecretHandle.plain(it.value)
                        } +
                        (leased?.env.orEmpty()),
                    sandbox = stageShOptions.sandbox.copy(
                        pathKeep = stageShOptions.sandbox.pathKeep + toolPathKeep(materializations),
                    ),
                )
                invokeBodyChildren(
                    block = block,
                    runId = runId,
                    stageName = stageName,
                    stageIndex = stageIndex,
                    stepIndex = stepIndex,
                    childShOptions = childShOptions,
                    parentBodyPath = parentBodyPath,
                    spanScope = spanScope.withAmbient(childContext),
                    reentry = reentry,
                    leaseBindings = definition.credentials,
                )
            } finally {
                cleanup = leased?.close() ?: CredentialScopeCleanup.Cleaned
            }
            return mergeBodyAndCleanup(bodyOutcome, cleanup)
        } finally {
            handles.reversed().forEach { it.close() }
        }
    }

    /**
     * Acquires every tool the definition declares, appending each handle to
     * [handles] in declaration order, or answers the refusal that stopped
     * the acquisition. Handles acquired before a refusal stay in the list:
     * the caller's `finally` releases them in reverse order either way.
     */
    private fun acquireEnvironmentTools(
        definition: dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment,
        handles: MutableList<dev.rubentxu.pipeline.v2.domain.tool.ToolHandle>,
    ): dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal? {
        for (requirement in definition.tools) {
            when (val acquisition = toolProvider.acquire(requirement)) {
                is dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition.Acquired ->
                    handles.add(acquisition.handle)
                is dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition.Refused ->
                    return dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal.ToolRefused(
                        acquisition.reason,
                    )
            }
        }
        return null
    }

    /**
     * Refuses an environment activation before any child runs, and publishes the refusal.
     *
     * The event is the observable record: the rejection happens before any
     * child step starts, so without it an observer would see a stage fail
     * with no step naming why. The returned outcome carries the same named
     * reason and its classified failure kind.
     */
    private fun refuseEnvironmentActivation(
        block: BlockStepNode,
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        reason: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal,
    ): StepOutcome {
        eventSink.append(
            dev.rubentxu.pipeline.v2.events.StepFailed(
                eventId = idGenerator.next(),
                runId = runId.value,
                sequence = 0L,
                occurredAt = clock.now(),
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stepName = block.pluginStepId.value,
                stepType = "withEnvironment",
                failureKind = reason.failureKind,
                message = reason.message,
            ),
        )
        return StepOutcome.Failure(
            PipelineFailure(reason.failureKind, "withEnvironment: ${reason.message}"),
        )
    }

    /** The operation id the pinned environment identity of one activation is filed under. */
    private fun environmentPinOperationId(
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
    ): String = OpId(runId.value, stageIndex, stepIndex, bodyPath = parentBodyPath).format() +
        ENVIRONMENT_PIN_SUFFIX

    /** The head of one environment entry: the reference it resolves under, or why it cannot. */
    private sealed interface EnvironmentEntryHead {
        data class Resolved(
            val effectiveReference: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference,
        ) : EnvironmentEntryHead

        data class Unreadable(
            val refusal: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal,
        ) : EnvironmentEntryHead
    }

    /**
     * The reference this entry resolves under.
     *
     * A resumed entry resolves the identity the first entry journaled, never the declared
     * reference again: the catalogue may have moved, and the run must not move with it.
     */
    private fun environmentEntryHead(
        recordedPin: DurableOperation?,
        reference: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference,
    ): EnvironmentEntryHead =
        if (recordedPin == null) {
            EnvironmentEntryHead.Resolved(effectiveReference = reference)
        } else {
            pinnedReferenceOf(recordedPin, reference.name)?.let { EnvironmentEntryHead.Resolved(it) }
                ?: EnvironmentEntryHead.Unreadable(
                    dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal.InvalidDefinition(
                        "the journaled environment identity of '${reference.name}' cannot be read, " +
                            "so this run cannot continue under a known environment",
                    ),
                )
        }

    /**
     * Journals the pin when this is the first entry, before anything is acquired.
     *
     * A crash after the row resumes under the same identity; a crash before it ran no effect
     * under any identity yet.
     */
    private fun ensureEnvironmentPin(
        recordedPin: DurableOperation?,
        pinOperationId: String,
        block: BlockStepNode,
        runId: RunId,
        definition: dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment,
    ): dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal? =
        if (recordedPin != null) {
            null
        } else {
            recordEnvironmentPin(pinOperationId, block, runId, definition.pinnedReference())
        }

    /** The pinned reference a journal row records, or null when the row records none for [expectedName]. */
    private fun pinnedReferenceOf(
        row: DurableOperation,
        expectedName: String,
    ): dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference? {
        val params = row.input.params
        val name = params[ENVIRONMENT_PIN_NAME_KEY]?.jsonPrimitive?.contentOrNull ?: return null
        if (name != expectedName) return null
        val revision = params[ENVIRONMENT_PIN_REVISION_KEY]?.jsonPrimitive?.contentOrNull ?: return null
        val lock = params[ENVIRONMENT_PIN_LOCK_KEY]?.jsonPrimitive?.contentOrNull ?: return null
        return try {
            dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference(
                name = name,
                revision = revision,
                lock = Digest(lock),
            )
        } catch (invalid: IllegalArgumentException) {
            null
        }
    }

    /**
     * Journals [pinned] as the identity this activation runs under, before anything is acquired.
     *
     * The row carries the identity only — a name, a revision and a lock — because an identity is
     * safe to record and replay, while the values the definition activates are acquired again at
     * every entry and never written here.
     */
    private fun recordEnvironmentPin(
        pinOperationId: String,
        block: BlockStepNode,
        runId: RunId,
        pinned: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference,
    ): dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal? {
        val input = OperationInput(
            stepId = block.pluginStepId.value,
            params = mapOf(
                ENVIRONMENT_PIN_NAME_KEY to JsonPrimitive(pinned.name),
                ENVIRONMENT_PIN_REVISION_KEY to JsonPrimitive(requireNotNull(pinned.revision)),
                ENVIRONMENT_PIN_LOCK_KEY to JsonPrimitive(requireNotNull(pinned.lock).value),
            ),
            runId = runId.value + ENVIRONMENT_PIN_SUFFIX,
            attempt = DurableInvocationRecord.ATTEMPT,
        )
        val fingerprint = Fingerprint.compute(
            input,
            block.pluginStepId.value,
            ReplayPolicy.RERUN,
            DurableInvocationRecord.ATTEMPT,
        )
        return try {
            invocationRecord.admit(pinOperationId, fingerprint, input, alreadyJournaled = null)
            null
        } catch (duplicate: IllegalStateException) {
            // A concurrent entry won the write; this entry continues only under the identity it pinned.
            val recorded = invocationRecord.read(pinOperationId)?.let { pinnedReferenceOf(it, pinned.name) }
            if (recorded == pinned) {
                null
            } else {
                dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal.InvalidDefinition(
                    "the journaled environment identity of '${pinned.name}' was already pinned by " +
                        "another entry of this run and does not match the resolved definition",
                )
            }
        }
    }

    /**
     * Refuses a tool activation before any child runs, and publishes the refusal.
     *
     * The event is the observable record: the rejection happens before any
     * child step starts, so without it an observer would see a stage fail
     * with no step naming why. The returned outcome carries the same named
     * reason and its classified failure kind.
     */
    private fun refuseToolActivation(
        block: BlockStepNode,
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        reason: dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal,
    ): StepOutcome {
        eventSink.append(
            dev.rubentxu.pipeline.v2.events.StepFailed(
                eventId = idGenerator.next(),
                runId = runId.value,
                sequence = 0L,
                occurredAt = clock.now(),
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stepName = block.pluginStepId.value,
                stepType = "withTools",
                failureKind = reason.failureKind,
                message = reason.message,
            ),
        )
        return StepOutcome.Failure(
            PipelineFailure(reason.failureKind, "withTools: ${reason.message}"),
        )
    }

    /**
     * emit a typed [dev.rubentxu.pipeline.v2.events.StepFailed] for a credential-lease
     * admission failure. The lease rejection happens BEFORE any child StepStarted, so
     * this event is the only per-step observability the outcome has.
     *
     * ## Why this event carries no operation identity
     *
     * A step of a parallel branch publishes the operation it runs as, because the indices do
     * not name it: two branches of one stage run steps with the same stage index and the same
     * step index. This event publishes NO operation, and that is not an omission.
     *
     * The step whose lease was refused is a BODY owner: `core.withCredentials` is dispatched
     * by the canonical engine, so the body owner is not a durable operation of its own — its
     * CHILDREN are. The rejection happens before any child exists, so there is no operation to
     * name: naming one would publish an identity nothing answers to, and a consumer would look
     * for bytes that were never written.
     */
    private fun emitCredentialLeaseAdmissionFailure(
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        stepName: String,
        stepType: String,
        failureKind: dev.rubentxu.pipeline.v2.domain.FailureKind,
        message: String,
    ) {
        eventSink.append(
            dev.rubentxu.pipeline.v2.events.StepFailed(
                eventId = idGenerator.next(),
                runId = runId.value,
                sequence = 0L,
                occurredAt = clock.now(),
                // The stage this rejection belongs to. The rejection happens before the body's own
                // step starts, so this event is the only thing that says which stage the run
                // stopped in, and it has to say it itself.
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stepName = stepName,
                stepType = stepType,
                failureKind = failureKind,
                message = message,
            ),
        )
    }

    private companion object {
        // The namespace of the pin row, so it never occupies the operation id or the run id of a step.
        const val ENVIRONMENT_PIN_SUFFIX = "-environment-pin"
        const val ENVIRONMENT_PIN_NAME_KEY = "environmentName"
        const val ENVIRONMENT_PIN_REVISION_KEY = "revision"
        const val ENVIRONMENT_PIN_LOCK_KEY = "lock"
    }
}
