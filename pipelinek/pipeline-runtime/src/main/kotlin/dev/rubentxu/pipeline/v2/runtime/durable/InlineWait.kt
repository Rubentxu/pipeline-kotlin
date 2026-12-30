package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilCompletion
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.WaitUntilCompleted
import dev.rubentxu.pipeline.v2.events.WaitUntilPolled
import kotlinx.coroutines.delay

/**
 * The inline wait-until loop: the predicate-and-backoff drive of a wait
 * whose body runs with no control journal bound.
 *
 * The loop state — the overall start instant, the poll count and the
 * current backoff interval — lives here and nowhere else, so the
 * transition of one poll into the next has one owner. The caller hands
 * over the already-read facts (the declared cadence, the run and the
 * parent body path) and the predicate itself as a suspending function of
 * the poll's body path; the child dispatch the predicate performs stays
 * behind that function, with the caller that owns the block coordinates
 * and the dispatcher. Nothing durable is read or written here: the inline
 * path resolves no journal, so a poll's identity is the path the caller
 * handed over plus the segment this loop appends for that poll, and the
 * contractual identity of the aggregate is resolved once, by the caller,
 * before this loop is entered.
 *
 * Guarantees, identical to the durable branch:
 *  - the initial interval is waited once, before the first poll, and only
 *    when it is positive;
 *  - the interval doubles after each unsatisfied poll, capped at the
 *    declared ceiling, and the poll that ran with an interval already at
 *    the ceiling is the last poll — the ceiling is the deadline;
 *  - exactly one [WaitUntilPolled] is published per poll, after the poll
 *    ran and carrying its measured duration and verdict, and exactly one
 *    [WaitUntilCompleted] is published at the terminal, projected from
 *    the same [WaitUntilCompletion] algebra the durable branch uses, so
 *    the two branches cannot disagree on when a wait ends or on how it
 *    says so;
 *  - cancellation is never caught: a cancelled sleep or a cancelled
 *    predicate propagates to the caller, no further poll is launched and
 *    no terminal is published for a wait that never concluded.
 *
 * The sleep is a named seam rather than a direct call so a test can drive
 * the loop with a controlled clock — record the intervals, or park the
 * loop on a barrier and cancel it there — instead of waiting in real
 * time. Production passes the coroutine delay.
 */
internal class InlineWait(
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val sleeper: suspend (delayMs: Long) -> Unit = { delayMs -> delay(delayMs) },
) {

    /**
     * Polls until the predicate holds or the backoff ceiling is reached.
     *
     * @param poll the predicate: receives the poll's own body path (the
     *   parent path plus this poll's segment) and returns the body's
     *   outcome. Only [StepOutcome.Success] satisfies the wait; every
     *   other outcome polls again while budget remains.
     */
    suspend fun execute(
        initialRecurrencePeriodMs: Long,
        maxBackoffMs: Long,
        runId: RunId,
        parentBodyPath: List<BlockSegment>,
        poll: suspend (pollBodyPath: List<BlockSegment>) -> StepOutcome,
    ): StepOutcome {
        val overallStartMs = clock.now().toEpochMilli()
        // Initial sleep before first poll
        if (initialRecurrencePeriodMs > 0) {
            sleeper(initialRecurrencePeriodMs)
        }

        var currentBackoffMs = initialRecurrencePeriodMs
        var pollCount = 0

        while (true) {
            pollCount++
            val pollAttemptPath = parentBodyPath + BlockSegment(pollCount, PluginStepId("wait-until-poll"))
            val pollStartMs = clock.now().toEpochMilli()

            val pollOutcome = poll(pollAttemptPath)

            val pollDurationMs = clock.now().toEpochMilli() - pollStartMs

            // ONE event per attempt, same rule as the durable branch: the
            // poll's own record, with the measured duration and the evaluated
            // verdict. There is no mirror emitted before the body runs.
            eventSink.append(
                WaitUntilPolled(
                    eventId = idGenerator.next(),
                    runId = runId.value,
                    sequence = 0L,
                    occurredAt = clock.now(),
                    attempt = pollCount,
                    durationMs = pollDurationMs,
                    conditionResult = pollOutcome is StepOutcome.Success,
                ),
            )

            when (pollOutcome) {
                is StepOutcome.Success -> {
                    // Condition satisfied. The terminal is projected from the
                    // SAME algebra the durable branch projects it from, so
                    // the wire token and the typed result cannot disagree
                    // between the two branches.
                    val completion = WaitUntilCompletion.Satisfied
                    val totalDurationMs = clock.now().toEpochMilli() - overallStartMs
                    eventSink.append(
                        WaitUntilCompleted(
                            eventId = idGenerator.next(),
                            runId = runId.value,
                            sequence = 0L,
                            occurredAt = clock.now(),
                            totalAttempts = pollCount,
                            totalDurationMs = totalDurationMs,
                            outcome = completion.wireOutcome,
                        ),
                    )
                    return completion.toStepOutcome()
                }
                else -> {
                    // Condition not satisfied (failure, unstable, etc.) — retry with backoff
                    if (currentBackoffMs >= maxBackoffMs) {
                        // THE CEILING IS THE DEADLINE. This poll ran with an
                        // interval that had reached the ceiling, so it was the
                        // LAST poll: the condition did not hold, and the wait
                        // ends here. Same rule, same terminal and same message
                        // as the durable branch, because both project it from
                        // [WaitUntilCompletion].
                        val completion = WaitUntilCompletion.DeadlineExceeded(
                            attempt = pollCount,
                            ceilingMs = maxBackoffMs,
                        )
                        val totalDurationMs = clock.now().toEpochMilli() - overallStartMs
                        eventSink.append(
                            WaitUntilCompleted(
                                eventId = idGenerator.next(),
                                runId = runId.value,
                                sequence = 0L,
                                occurredAt = clock.now(),
                                totalAttempts = pollCount,
                                totalDurationMs = totalDurationMs,
                                outcome = completion.wireOutcome,
                            ),
                        )
                        return completion.toStepOutcome()
                    }
                    // Exponential backoff: double currentBackoffMs, cap at maxBackoffMs
                    currentBackoffMs = minOf(currentBackoffMs * 2, maxBackoffMs)
                    sleeper(currentBackoffMs)
                }
            }
        }
    }
}

