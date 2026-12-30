package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialLeaseAdmission
import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.step.BodyPolicyResolution
import dev.rubentxu.pipeline.v2.domain.step.BodyPolicyResolver
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions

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

    // The credential lease preamble: admission, the leased overlay and the release live
    // with their own owner; this dispatch only routes the projection to it.
    private val credentialBody = CredentialBody(
        leaseAdmission = leaseAdmission,
        bodyExecutionEngine = bodyExecutionEngine,
        eventSink = eventSink,
        clock = clock,
        idGenerator = idGenerator,
    )

    // The tool activation preamble: acquisition, the composed environment and the
    // handle release live with their own owner; this dispatch only routes to it.
    private val toolBody = ToolBody(
        toolProvider = toolProvider,
        bodyExecutionEngine = bodyExecutionEngine,
        eventSink = eventSink,
        clock = clock,
        idGenerator = idGenerator,
    )

    // The environment pin: the operation identity an activation is filed under, the
    // identity its first entry journals and the reuse of that identity on re-entry
    // live with their own owner; this dispatch only routes the activation through it.
    private val environmentPin = EnvironmentPin(invocationRecord)

    // The environment activation preamble: pinning, tool and credential
    // acquisition in order, the body under the composed environment and the
    // inverse-order release live with their own owner; this dispatch only
    // routes the activation through it.
    private val environmentBody = EnvironmentBody(
        environmentPin = environmentPin,
        environmentProvider = environmentProvider,
        toolProvider = toolProvider,
        leaseAdmission = leaseAdmission,
        credentialBody = credentialBody,
        bodyExecutionEngine = bodyExecutionEngine,
        eventSink = eventSink,
        clock = clock,
        idGenerator = idGenerator,
    )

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
            is BodyExecutionProjection.ToolActivation -> return toolBody.execute(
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
            is BodyExecutionProjection.EnvironmentActivation -> return environmentBody.execute(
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
            is BodyExecutionProjection.CredentialLease -> return credentialBody.execute(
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
        // [CredentialBody.execute], the tool path through [ToolBody.execute]
        // and the environment path through [EnvironmentBody.execute], each
        // that preamble's own owner.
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
}
