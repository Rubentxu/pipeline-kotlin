package dev.rubentxu.pipeline.v2.application

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Follow keeps the lanes apart over time: a console follow ends when its
 * streams seal and delivers only the named channel; an event follow ends at
 * the finished run and delivers the echo event, never process bytes.
 */
class ObserveChannelFollowTest {

    @Test
    fun `follow on the console lane delivers only the named channel and ends sealed`() {
        val captured = ObserveCapturedStreams()
        val outcome = MainObserveCli.follow(
            observeLanes, OBSERVE_RUN_ID,
            observeParsed(OBSERVE_RUN_ID, "--view", "console", "--format", "text", "--channel", "stderr"),
            ObserveNeverStop, captured.out, captured.diagnostics,
        )
        assertTrue(outcome is ObserveOutcome.Followed, "the console follow did not end as a follow: $outcome")
        assertTrue(OBSERVE_STDERR_MARKER in captured.text, "named stderr bytes were not followed: ${captured.text}")
        assertFalse(OBSERVE_STDOUT_MARKER in captured.text, "stdout leaked into a stderr follow: ${captured.text}")
        assertFalse(OBSERVE_ECHO_MARKER in captured.text, "the console lane leaked an event: ${captured.text}")
    }

    @Test
    fun `follow on the event lane delivers the echo event without process output`() {
        val captured = ObserveCapturedStreams()
        val outcome = MainObserveCli.follow(
            observeLanes, OBSERVE_RUN_ID,
            observeParsed(OBSERVE_RUN_ID, "--view", "events", "--format", "jsonl"),
            ObserveNeverStop, captured.out, captured.diagnostics,
        )
        assertTrue(outcome is ObserveOutcome.Followed, "the event follow did not end as a follow: $outcome")
        assertTrue(OBSERVE_ECHO_MARKER in captured.text, "the echo event was not followed: ${captured.text}")
        assertFalse(OBSERVE_STDOUT_MARKER in captured.text, "stdout leaked into the event follow: ${captured.text}")
        assertFalse(OBSERVE_STDERR_MARKER in captured.text, "stderr leaked into the event follow: ${captured.text}")
    }
}
