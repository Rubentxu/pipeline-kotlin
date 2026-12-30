package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.boundPurpose
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.CredentialUsed
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions

/**
 * The invocation of a scoped body's children through the coordinator's
 * dispatch seam: the projected child options plus the [BodyChildDispatcher]
 * port become the ordered child outcomes.
 *
 * The caller hands over already-read facts — the block, the run and stage
 * coordinates, the projected child [ShOptions], the parent body path and
 * the span scope — and this owner iterates them. Each child travels with
 * the deterministic path `parentBodyPath + BlockSegment(childIndex,
 * childKey)` and is dispatched through the narrowest existing port, the
 * one-value [StepDispatchRequest] seam every other caller uses, so no
 * second dispatch shape exists. After each dispatch, and before its
 * verdict is acted on, one [CredentialUsed] is announced per lease
 * binding still in force for that child. The first [StepOutcome.Failure]
 * or [StepOutcome.Unstable] ends the body and travels back unchanged;
 * every other outcome continues to the next child, and a body whose
 * children all complete — or that has none — returns [StepOutcome.Success].
 *
 * Nothing is caught here: a dispatcher that throws, by cancellation or
 * otherwise, propagates to the caller before that child's credential use
 * is announced and before any following child is dispatched, so a caller
 * that retries re-enters with its own attempt segment rather than this
 * loop silently repeating a child.
 */
internal class ChildInvocation(
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) {

    suspend fun invoke(
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        childShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        leaseBindings: List<CredentialBindingSpec> = emptyList(),
        dispatcher: BodyChildDispatcher,
    ): StepOutcome {
        for ((childIndex, child) in block.body.withIndex()) {
            val childOpId = OpId(
                runId.value,
                stageIndex,
                stepIndex,
                branchIndex = null,
                bodyPath = parentBodyPath + BlockSegment(childIndex, child.pluginStepId),
            )
            val childOutcome = dispatcher.dispatchChild(
                StepDispatchRequest(
                    step = child,
                    runId = runId,
                    stageName = stageName,
                    stageIndex = stageIndex,
                    stepIndex = stepIndex,
                    shOptions = childShOptions,
                    bodyPath = childOpId.bodyPath,
                    spanScope = spanScope,
                ),
            )
            if (leaseBindings.isNotEmpty()) {
                for (binding in leaseBindings) {
                    eventSink.append(
                        CredentialUsed(
                            eventId = idGenerator.next(),
                            runId = runId.value,
                            sequence = 0L,
                            occurredAt = clock.now(),
                            credentialsId = binding.credentialsId,
                            // The purpose comes from the binding's single
                            // domain authority, which covers every kind.
                            purpose = binding.boundPurpose,
                            stepIndex = childIndex,
                        ),
                    )
                }
            }
            when (childOutcome) {
                is StepOutcome.Failure, is StepOutcome.Unstable -> return childOutcome
                else -> { /* continue to the next child */ }
            }
        }
        return StepOutcome.Success
    }
}
