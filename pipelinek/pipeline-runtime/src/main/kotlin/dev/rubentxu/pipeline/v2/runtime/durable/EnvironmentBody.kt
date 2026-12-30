package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentComposition
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentProvider
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import dev.rubentxu.pipeline.v2.domain.environment.composeReusableEnvironment
import dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation
import dev.rubentxu.pipeline.v2.domain.step.BodyContextProjection
import dev.rubentxu.pipeline.v2.domain.step.BodyRuntimeValue
import dev.rubentxu.pipeline.v2.domain.step.deriveChildExecutionContext
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolHandle
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StepFailed
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialLeaseAdmission
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeCleanup
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.LeaseAdmission
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions

/**
 * A reusable environment activation as a body preamble, composing the tool
 * and credential preambles under one rule: pinning, acquisition, the body
 * under the composed environment, and release in the inverse order live here.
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
internal class EnvironmentBody(
    private val environmentPin: EnvironmentPin,
    private val environmentProvider: EnvironmentProvider,
    private val toolProvider: ToolProvider,
    private val leaseAdmission: CredentialLeaseAdmission,
    private val credentialBody: CredentialBody,
    private val bodyExecutionEngine: BodyExecutionEngine,
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) {

    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    suspend fun execute(
        reference: EnvironmentReference,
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
        val pinOperationId = environmentPin.operationId(runId, stageIndex, stepIndex, parentBodyPath)
        val recordedPin = environmentPin.read(pinOperationId)
        val effectiveReference = when (val entry = environmentPin.entryHead(recordedPin, reference)) {
            is EnvironmentPin.EnvironmentEntryHead.Resolved -> entry.effectiveReference
            is EnvironmentPin.EnvironmentEntryHead.Unreadable ->
                return refuse(block, runId, stageIndex, stepIndex, entry.refusal)
        }
        val definition = when (val resolution = environmentProvider.resolve(effectiveReference)) {
            is EnvironmentResolution.Resolved -> resolution.definition
            is EnvironmentResolution.Refused ->
                return refuse(block, runId, stageIndex, stepIndex, resolution.reason)
        }
        when (val preflight = composeReusableEnvironment(
            parentPath = null,
            definition = definition,
            materializations = emptyList(),
        )) {
            is EnvironmentComposition.Composed -> Unit
            is EnvironmentComposition.Refused ->
                return refuse(block, runId, stageIndex, stepIndex, preflight.reason)
        }
        environmentPin.ensure(
            recordedPin, pinOperationId, block.pluginStepId.value, runId, definition,
        )?.let { refusal ->
            return refuse(block, runId, stageIndex, stepIndex, refusal)
        }
        val handles = mutableListOf<ToolHandle>()
        try {
            acquireEnvironmentTools(definition, handles)?.let { refusal ->
                return refuse(block, runId, stageIndex, stepIndex, refusal)
            }
            val materializations = handles.map { it.materialization }
            val parentPath = stageShOptions.env["PATH"]?.materialize() ?: System.getenv("PATH")
            val composed = when (
                val composition = composeReusableEnvironment(
                    parentPath = parentPath,
                    definition = definition,
                    materializations = materializations,
                )
            ) {
                is EnvironmentComposition.Composed -> composition
                is EnvironmentComposition.Refused ->
                    return refuse(block, runId, stageIndex, stepIndex, composition.reason)
            }
            val leased = if (definition.credentials.isEmpty()) {
                null
            } else {
                when (val admission = leaseAdmission.admit(definition.credentials, runId)) {
                    is LeaseAdmission.Acquired -> admission.scope
                    is LeaseAdmission.Refused -> {
                        credentialBody.emitAdmissionFailure(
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
                    val derived = deriveChildExecutionContext(
                        parent = spanScope.ambient,
                        projection = BodyContextProjection.EnvironmentActivation,
                        runtime = BodyRuntimeValue.EnvironmentActivationValue(
                            name = definition.name,
                            revision = definition.revision,
                            lock = definition.lockDigest(),
                            materializations = materializations,
                            credentials = leased?.credentials
                                ?: definition.credentials.map { it.credentialsId },
                        ),
                    )
                ) {
                    is BodyContextDerivation.Derived -> derived.context
                    is BodyContextDerivation.Rejected ->
                        return refuse(
                            block,
                            runId,
                            stageIndex,
                            stepIndex,
                            EnvironmentRefusal.InvalidDefinition(
                                "the activation could not be projected: ${derived.reason}",
                            ),
                        )
                }
                val childShOptions = stageShOptions.copy(
                    env = stageShOptions.env +
                        composed.environment.mapValues {
                            SecretHandle.plain(it.value)
                        } +
                        (leased?.env.orEmpty()),
                    sandbox = stageShOptions.sandbox.copy(
                        pathKeep = stageShOptions.sandbox.pathKeep + toolPathKeep(materializations),
                    ),
                )
                bodyExecutionEngine.invokeBodyChildren(
                    block = block,
                    runId = runId,
                    stageName = stageName,
                    stageIndex = stageIndex,
                    stepIndex = stepIndex,
                    childShOptions = childShOptions,
                    parentBodyPath = parentBodyPath,
                    spanScope = spanScope.withAmbient(childContext),
                    leaseBindings = definition.credentials,
                    dispatcher = reentry,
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
        definition: ReusableEnvironment,
        handles: MutableList<ToolHandle>,
    ): EnvironmentRefusal? {
        for (requirement in definition.tools) {
            when (val acquisition = toolProvider.acquire(requirement)) {
                is ToolAcquisition.Acquired -> handles.add(acquisition.handle)
                is ToolAcquisition.Refused ->
                    return EnvironmentRefusal.ToolRefused(acquisition.reason)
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
    private fun refuse(
        block: BlockStepNode,
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        reason: EnvironmentRefusal,
    ): StepOutcome {
        eventSink.append(
            StepFailed(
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
}
