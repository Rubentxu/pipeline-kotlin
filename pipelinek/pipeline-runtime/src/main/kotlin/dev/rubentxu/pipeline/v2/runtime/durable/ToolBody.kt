package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation
import dev.rubentxu.pipeline.v2.domain.step.BodyContextProjection
import dev.rubentxu.pipeline.v2.domain.step.BodyRuntimeValue
import dev.rubentxu.pipeline.v2.domain.step.deriveChildExecutionContext
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolComposition
import dev.rubentxu.pipeline.v2.domain.tool.ToolHandle
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.domain.tool.composeToolEnvironment
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StepFailed
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions

/**
 * A tool activation as a body preamble: one owner for acquiring the tools,
 * running the body under the composed environment, and releasing the handles.
 *
 * Each requirement is acquired from the provider before any child runs; a
 * refusal returns before dispatch with the reason named, and a composition
 * that cannot be decided does the same. On success the children run under
 * options derived from the stage's own — the parent value is copied, never
 * mutated, so siblings and the caller keep the environment they had — and
 * the context they receive records only the releases, never the paths.
 *
 * Handles are acquired in declaration order and released in the reverse
 * order when the scope ends, on success, on failure and on cancellation
 * alike: the close is the `finally` of the same attempt that ran the body.
 * A handle's close cannot fail the scope by its own contract, so the body's
 * outcome is never replaced by a release failure here.
 */
internal class ToolBody(
    private val toolProvider: ToolProvider,
    private val bodyExecutionEngine: BodyExecutionEngine,
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) {

    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    suspend fun execute(
        requirements: List<ToolRequirement>,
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
        val handles = mutableListOf<ToolHandle>()
        try {
            for (requirement in requirements) {
                when (val acquisition = toolProvider.acquire(requirement)) {
                    is ToolAcquisition.Acquired -> handles.add(acquisition.handle)
                    is ToolAcquisition.Refused ->
                        return refuse(
                            block, runId, stageIndex, stepIndex, acquisition.reason,
                        )
                }
            }
            val materializations = handles.map { it.materialization }
            val parentPath = stageShOptions.env["PATH"]?.materialize() ?: System.getenv("PATH")
            val composed = when (
                val composition = composeToolEnvironment(parentPath, materializations)
            ) {
                is ToolComposition.Composed -> composition
                is ToolComposition.Refused ->
                    return refuse(block, runId, stageIndex, stepIndex, composition.reason)
            }
            val childContext = when (
                val derived = deriveChildExecutionContext(
                    parent = spanScope.ambient,
                    projection = BodyContextProjection.ToolActivation,
                    runtime = BodyRuntimeValue.ToolValue(materializations),
                )
            ) {
                is BodyContextDerivation.Derived -> derived.context
                is BodyContextDerivation.Rejected ->
                    return refuse(
                        block,
                        runId,
                        stageIndex,
                        stepIndex,
                        ToolRefusal.InvalidDescriptor(
                            requirements.first(),
                            "the activation could not be projected: ${derived.reason}",
                        ),
                    )
            }
            val childShOptions = stageShOptions.copy(
                env = stageShOptions.env + composed.environment.mapValues {
                    SecretHandle.plain(it.value)
                },
                sandbox = stageShOptions.sandbox.copy(
                    pathKeep = stageShOptions.sandbox.pathKeep + toolPathKeep(materializations),
                ),
            )
            return bodyExecutionEngine.invokeBodyChildren(
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                childShOptions = childShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = spanScope.withAmbient(childContext),
                dispatcher = reentry,
            )
        } finally {
            handles.reversed().forEach { it.close() }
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
    private fun refuse(
        block: BlockStepNode,
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        reason: ToolRefusal,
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
                stepType = "withTools",
                failureKind = reason.failureKind,
                message = reason.message,
            ),
        )
        return StepOutcome.Failure(
            PipelineFailure(reason.failureKind, "withTools: ${reason.message}"),
        )
    }
}
