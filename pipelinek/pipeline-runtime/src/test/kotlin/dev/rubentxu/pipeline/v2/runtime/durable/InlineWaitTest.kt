package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.WaitUntilCompleted
import dev.rubentxu.pipeline.v2.events.WaitUntilPolled
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The inline wait loop, driven by a controlled clock.
 *
 * ## THE GUARANTEE
 *
 * The loop turns a predicate and a backoff cadence into one outcome:
 * it polls until the predicate holds or the poll that ran at the backoff
 * ceiling fails, publishing one `WaitUntilPolled` per poll and one
 * `WaitUntilCompleted` at the terminal. A cancellation — parked inside a
 * sleep by a barrier, as a caller cancelling the wait would do — launches
 * no further poll and publishes no terminal. This path holds no journal,
 * so the cancelled wait leaves nothing durable behind either.
 *
 * ## WHY THIS INSTRUMENT
 *
 * The sleep is the seam under test, so it is replaced: rows record the
 * intervals instead of waiting in real time, and the cancellation row
 * parks the loop inside the backoff sleep on a latch and cancels it
 * there, which interleaves the failure exactly where a real cancellation
 * lands. The predicate is scripted for the same reason — the question is
 * the loop's transitions, not the body's behaviour. The clock never
 * moves, so every measured duration is zero and the rows assert on
 * attempts, verdicts and intervals, never on instants.
 */
class InlineWaitTest {

    @Test
    fun `polls with doubling backoff until the predicate holds`() {
        val sink = RecordingEventSink()
        val delays = mutableListOf<Long>()
        val scripted = ScriptedPoll(failure("not yet"), failure("not yet"), StepOutcome.Success)
        val wait = inlineWait(sink) { delayMs -> delays += delayMs }

        val outcome = runBlocking {
            wait.execute(
                initialRecurrencePeriodMs = 100L,
                maxBackoffMs = 1_000L,
                runId = RUN_ID,
                parentBodyPath = parentPath(),
            ) { path -> scripted.poll(path) }
        }

        assertEquals(StepOutcome.Success, outcome)
        // The initial interval, then the ladder doubling from it.
        assertEquals(listOf(100L, 200L, 400L), delays)
        assertEquals(
            listOf(1, 2, 3).map { poll -> parentPath() + BlockSegment(poll, PluginStepId("wait-until-poll")) },
            scripted.paths,
            "each poll owns its segment of the parent path",
        )
        assertEquals(
            listOf("polled:1:false", "polled:2:false", "polled:3:true", "completed:completed:3"),
            waitEvents(sink),
        )
    }

    @Test
    fun `the poll that runs at the backoff ceiling is the last poll`() {
        val sink = RecordingEventSink()
        val delays = mutableListOf<Long>()
        val scripted = ScriptedPoll(failure("no"), failure("no"), failure("no"), failure("no"))
        val wait = inlineWait(sink) { delayMs -> delays += delayMs }

        val outcome = runBlocking {
            wait.execute(
                initialRecurrencePeriodMs = 100L,
                maxBackoffMs = 250L,
                runId = RUN_ID,
                parentBodyPath = parentPath(),
            ) { path -> scripted.poll(path) }
        }

        val failureOutcome = assertInstanceOf(StepOutcome.Failure::class.java, outcome)
        assertEquals(FailureKind.TIMEOUT, failureOutcome.failure.kind)
        assertEquals("waitUntil deadline exceeded at poll 3 (250ms backoff ceiling)", failureOutcome.failure.message)
        // 100 doubled, then capped at the ceiling; the poll at the ceiling ends the wait.
        assertEquals(listOf(100L, 200L, 250L), delays)
        assertEquals(3, scripted.paths.size, "no poll runs after the ceiling poll")
        assertEquals(
            listOf("polled:1:false", "polled:2:false", "polled:3:false", "completed:deadline-exceeded:3"),
            waitEvents(sink),
        )
    }

    @Test
    fun `cancelling the backoff sleep prevents the next poll`() {
        val sink = RecordingEventSink()
        val delays = mutableListOf<Long>()
        val enteredBackoff = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val scripted = ScriptedPoll(failure("no"), failure("no"), failure("no"))
        val wait = inlineWait(sink) { delayMs ->
            delays += delayMs
            if (delays.size == 2) {
                enteredBackoff.complete(Unit)
                never.await()
            }
        }

        val thrown = runBlocking {
            val waiting = async {
                wait.execute(
                    initialRecurrencePeriodMs = 100L,
                    maxBackoffMs = 1_000L,
                    runId = RUN_ID,
                    parentBodyPath = parentPath(),
                ) { path -> scripted.poll(path) }
            }
            enteredBackoff.await()
            waiting.cancel()
            try {
                waiting.await()
                null
            } catch (cancelled: CancellationException) {
                cancelled
            }
        }

        assertNotNull(thrown, "the cancellation reaches the caller instead of being folded into an outcome")
        assertTrue(thrown is CancellationException)
        assertEquals(listOf(100L, 200L), delays)
        assertEquals(1, scripted.paths.size, "the cancelled wait never polls again")
        // The one poll that ran is recorded; no terminal concludes a wait that never ended.
        assertEquals(listOf("polled:1:false"), waitEvents(sink))
    }

    @Test
    fun `cancelling the initial sleep launches no poll`() {
        val sink = RecordingEventSink()
        val delays = mutableListOf<Long>()
        val scripted = ScriptedPoll(StepOutcome.Success)
        val wait = inlineWait(sink) { delayMs ->
            delays += delayMs
            throw CancellationException("cancelled before the first poll")
        }

        val thrown = runBlocking {
            val waiting = async {
                wait.execute(
                    initialRecurrencePeriodMs = 100L,
                    maxBackoffMs = 1_000L,
                    runId = RUN_ID,
                    parentBodyPath = parentPath(),
                ) { path -> scripted.poll(path) }
            }
            try {
                waiting.await()
                null
            } catch (cancelled: CancellationException) {
                cancelled
            }
        }

        assertNotNull(thrown, "the cancellation reaches the caller instead of being folded into an outcome")
        assertEquals(listOf(100L), delays)
        assertEquals(0, scripted.paths.size, "no poll ran")
        assertEquals(emptyList<String>(), waitEvents(sink), "no wait event was published")
    }

    @Test
    fun `an unstable poll does not satisfy the predicate`() {
        val sink = RecordingEventSink()
        val delays = mutableListOf<Long>()
        val scripted = ScriptedPoll(StepOutcome.Unstable, StepOutcome.Success)
        val wait = inlineWait(sink) { delayMs -> delays += delayMs }

        val outcome = runBlocking {
            wait.execute(
                initialRecurrencePeriodMs = 0L,
                maxBackoffMs = 1_000L,
                runId = RUN_ID,
                parentBodyPath = parentPath(),
            ) { path -> scripted.poll(path) }
        }

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(2, scripted.paths.size, "the unstable poll was retried, not accepted")
        assertEquals(
            listOf("polled:1:false", "polled:2:true", "completed:completed:2"),
            waitEvents(sink),
        )
    }

    // --- the fixtures ------------------------------------------------------

    private fun inlineWait(
        sink: RecordingEventSink,
        sleeper: suspend (Long) -> Unit,
    ): InlineWait = InlineWait(
        eventSink = sink,
        clock = FixedClock,
        idGenerator = SequentialIdGenerator(),
        sleeper = sleeper,
    )

    private fun failure(message: String): StepOutcome =
        StepOutcome.Failure(PipelineFailure(FailureKind.SCRIPT, message))

    private fun parentPath(): List<BlockSegment> = listOf(BlockSegment(0, PluginStepId("body")))

    private fun waitEvents(sink: RecordingEventSink): List<String> = sink.events.mapNotNull { event ->
        when (event) {
            is WaitUntilPolled -> "polled:${event.attempt}:${event.conditionResult}"
            is WaitUntilCompleted -> "completed:${event.outcome}:${event.totalAttempts}"
            else -> null
        }
    }

    /** The predicate, scripted: each poll consumes the next outcome and keeps its path. */
    private class ScriptedPoll(vararg outcomes: StepOutcome) {

        private val remaining: MutableList<StepOutcome> = outcomes.toMutableList()
        val paths: MutableList<List<BlockSegment>> = mutableListOf()

        suspend fun poll(path: List<BlockSegment>): StepOutcome {
            paths += path
            check(remaining.isNotEmpty()) { "poll launched beyond the scripted outcomes" }
            return remaining.removeAt(0)
        }
    }

    /** A clock that never moves; the rows assert on attempts and intervals, not instants. */
    private object FixedClock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    /** An event sink that keeps whatever it is given, in order. */
    private class RecordingEventSink : EventSink {

        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events += event
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private companion object {
        val RUN_ID = RunId("run-1")
    }
}

