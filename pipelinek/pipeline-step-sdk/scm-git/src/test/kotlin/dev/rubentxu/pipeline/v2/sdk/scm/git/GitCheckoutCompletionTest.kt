package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.GitCheckoutCompleted
import dev.rubentxu.pipeline.v2.events.GitCheckoutStarted
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The successful checkout publishes ONE completion, measured once.
 *
 * **The guarantee.** Every route that succeeds — leaving the tree it found
 * alone, moving it, or cloning it — publishes exactly one
 * [GitCheckoutCompleted] event and a result, and the duration in the event
 * is the duration in the result: the same reading, taken once from a
 * monotonic source. The civil clock stamps the events and can jump
 * backwards while the checkout runs; a duration read from it would come
 * out negative, and a duration read twice would disagree with itself.
 * What is particular to each route is kept: the SHA read back from the
 * tree, the outcome enacted, whether the remote was polled, and the local
 * state found.
 *
 * **Why the clocks are controlled.** The monotonic sequence advances by a
 * different amount on every reading, so a second reading taken for the
 * result would publish a different duration and fail the equality. The
 * civil clock jumps back a day between the started and the completed
 * event, so a duration derived from the stamps would be negative and fail
 * the value. Neither clock is the system's: the test decides what time
 * does, and the checkout only decides what it publishes.
 */
class GitCheckoutCompletionTest {

    @TempDir
    lateinit var temp: Path

    @Test
    fun `an existing tree that already holds the declared commit publishes itself`() {
        val run = runCheckout(FakeGit(remote = LOCAL_SHA, head = LOCAL_SHA), poll = true, existingTree = true)

        assertSingleCompletion(run, LOCAL_SHA, GitCheckoutOutcome.ALREADY_CURRENT, remotePolled = true)
    }

    @Test
    fun `an existing tree that was not polled publishes itself as local`() {
        val run = runCheckout(FakeGit(head = LOCAL_SHA), poll = false, existingTree = true)

        assertSingleCompletion(run, LOCAL_SHA, GitCheckoutOutcome.LOCAL_ONLY, remotePolled = false)
    }

    @Test
    fun `a tree moved to the declared commit publishes the commit it now holds`() {
        val run = runCheckout(FakeGit(remote = REMOTE_SHA, head = LOCAL_SHA), poll = true, existingTree = true)

        assertSingleCompletion(run, REMOTE_SHA, GitCheckoutOutcome.UPDATED, remotePolled = true)
    }

    @Test
    fun `a tree cloned from the declared remote publishes the commit it holds`() {
        val run = runCheckout(FakeGit(remote = REMOTE_SHA, head = CLONED_SHA), poll = true, existingTree = false)

        assertSingleCompletion(run, CLONED_SHA, GitCheckoutOutcome.CLONED, remotePolled = true)
    }

    @Test
    fun `elapsed milliseconds convert monotonic readings and never go negative`() {
        assertEquals(
            250L,
            GitCheckoutExecutor.elapsedMillis(0L, 250_000_000L),
            "a quarter of a second of monotonic readings is 250 milliseconds, however either reading is anchored",
        )
        assertEquals(
            1L,
            GitCheckoutExecutor.elapsedMillis(1_000_000L, 2_999_999L),
            "a partial millisecond is truncated, not rounded into time that did not pass",
        )
        assertEquals(
            0L,
            GitCheckoutExecutor.elapsedMillis(250_000_000L, 0L),
            "a source that went backwards measured nothing: a negative duration is a number no reader can act on",
        )
    }

    /** One checkout run: its result, every event it published, and the civil clock it read. */
    private data class CompletedRun(
        val result: Result<GitCheckoutResult>,
        val sink: CapturingSink,
    )

    private fun runCheckout(git: FakeGit, poll: Boolean, existingTree: Boolean): CompletedRun {
        val civil = JumpingClock(START, START.minus(1, ChronoUnit.DAYS))
        val sink = CapturingSink()
        val executor = GitCheckoutExecutor(
            poll = GitPollExecutor(taskRuntime = git, controlRoot = temp.resolve("poll")),
            changelog = GitChangelogWriter(taskRuntime = git, controlRoot = temp.resolve("changelog")),
            credentialsApplier = null,
            clock = civil,
            taskRuntime = git,
            gitControlRoot = temp.resolve("control"),
        )
        executor.monotonicNanos = MonotonicSequence(0L, EXPECTED_DURATION_MS * 1_000_000L, 900_000_000L)
        val workspace = temp.resolve("workspace")
        if (existingTree) GitCheckoutFixtures.existingCheckout(workspace)
        val request = GitCheckoutFixtures.request(workspace, poll = poll).copy(eventSink = sink, clock = civil)
        return CompletedRun(executor.execute(request), sink)
    }

    private fun assertSingleCompletion(
        run: CompletedRun,
        sha: String,
        outcome: GitCheckoutOutcome,
        remotePolled: Boolean,
    ) {
        assertTrue(run.result.isSuccess, "the checkout failed: ${run.result.exceptionOrNull()?.message}")
        val result = run.result.getOrNull()!!
        assertEquals(sha, result.sha, "the published SHA is the commit the working tree holds")
        assertEquals(outcome, result.outcome, "the outcome says what this route did with the tree")
        assertEquals(remotePolled, result.remotePolled, "the result says whether the remote was asked")
        assertEquals(
            GitLocalState.CLEAN,
            result.localState,
            "the tree this route publishes carries no work that is not the run's",
        )
        assertEquals(
            EXPECTED_DURATION_MS,
            result.durationMs,
            "the duration comes from the monotonic readings (0 then a quarter second), not from " +
                "the civil clock that jumped backwards a day during the checkout",
        )

        val completed = run.sink.events.filterIsInstance<GitCheckoutCompleted>()
        assertEquals(1, completed.size, "a successful checkout publishes exactly one completion event")
        val event = completed.single()
        assertEquals(sha, event.sha, "the event publishes the same SHA as the result")
        assertEquals(
            result.durationMs,
            event.durationMs,
            "the event and the result carry the SAME duration: one reading, published twice, " +
                "never two readings that can disagree",
        )
        assertEquals(
            temp.resolve("workspace").resolve("changelog.txt").toString(),
            event.changelogPath,
            "the event names the changelog the checkout appends to",
        )

        val started = run.sink.events.filterIsInstance<GitCheckoutStarted>().single()
        assertEquals(START, started.occurredAt, "the checkout started under the civil clock's first reading")
        assertEquals(
            START.minus(1, ChronoUnit.DAYS),
            event.occurredAt,
            "the civil clock jumped backwards a day before the completion was stamped, so a " +
                "duration derived from the stamps would be negative: the published duration " +
                "survived the jump because it was never read from this clock",
        )
    }

    /** A sink that keeps every event the checkout publishes, in order. */
    private class CapturingSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    /**
     * A civil clock that answers its first reading and then jumps to a later
     * one, forever: the stamps after the jump all carry the jumped time.
     */
    private class JumpingClock(
        private val first: Instant,
        private val after: Instant,
    ) : Clock() {
        private var calls = 0

        override fun instant(): Instant {
            calls++
            return if (calls == 1) first else after
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /**
     * A monotonic source that advances a different amount on every reading:
     * the second reading is the expected duration, and any further reading
     * is a different one, so a duration taken twice cannot agree with itself.
     */
    private class MonotonicSequence(vararg values: Long) : () -> Long {
        private val values = values.toList()
        private var index = 0

        override fun invoke(): Long {
            val reading = values[index.coerceAtMost(values.lastIndex)]
            index++
            return reading
        }
    }

    private companion object {
        /** The civil reading the checkout starts under, before the jump. */
        val START: Instant = Instant.parse("2026-06-01T12:00:00Z")

        /** The second monotonic reading minus the first, in milliseconds. */
        const val EXPECTED_DURATION_MS = 250L

        const val REMOTE_SHA = GitCheckoutFixtures.REMOTE_SHA
        const val LOCAL_SHA = GitCheckoutFixtures.LOCAL_SHA
        const val CLONED_SHA = GitCheckoutFixtures.CLONED_SHA
    }
}
