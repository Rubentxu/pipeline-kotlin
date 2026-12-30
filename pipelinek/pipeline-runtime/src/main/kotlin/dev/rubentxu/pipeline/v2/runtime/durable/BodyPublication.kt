package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.CatchErrorTriggered
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StageMarkedUnstable

/**
 * The publication of a folding body: one owner for applying the scope's fold
 * to the outcome its children produced and publishing what the fold observed.
 *
 * The fold itself is a pure rule ([BodyOutcomeFolder]): it decides what the
 * scope's outcome becomes and which emissions that decision carries, and it
 * knows no clock, no event id and no run. This class is the effectful half of
 * that pair. It applies the fold first, so the scope's outcome is the folded
 * one, and then publishes the emissions in the order the fold declared them,
 * each carrying the injected clock and a fresh event id — a publication that
 * happened before the fold would describe the body's outcome rather than the
 * scope's, and an instant read from anywhere but the injected clock would put
 * a second clock in the durable path.
 *
 * The children are run by the caller, through the one shared child loop; this
 * class receives their typed outcome and never iterates a body itself. One
 * call publishes one fold exactly once: the outcome it returns and the events
 * it appends are the two halves of the same fact, produced together.
 */
internal class BodyPublication(
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) {

    /**
     * Applies [fold] to [bodyOutcome] and publishes what the fold observed.
     *
     * The ORDER is contract: the fold is applied FIRST, so the scope's outcome
     * is the folded one, and the publications follow in the order the fold
     * declared them.
     */
    fun publish(
        fold: BodyExecutionProjection.Folding,
        bodyOutcome: StepOutcome,
        runId: RunId,
        stageName: String,
    ): StepOutcome {
        val result = BodyOutcomeFolder.fold(fold.fold, fold.contract, bodyOutcome)
        result.emissions.forEach { emission ->
            when (emission) {
                is BodyFoldEmission.CaughtFailure -> eventSink.append(
                    CatchErrorTriggered(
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
                    StageMarkedUnstable(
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
