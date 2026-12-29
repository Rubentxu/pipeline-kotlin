package dev.rubentxu.pipeline.v2.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Replay keeps the lanes apart: the console lane carries stdout and stderr
 * bytes and never the echo event; the event lane carries the echo event and
 * never process bytes. Naming a channel keeps the two byte streams apart.
 */
class ObserveChannelSeparationTest {

    @Test
    fun `replay on the console lane delivers stdout and stderr without the echo event`() {
        val captured = ObserveCapturedStreams()
        val outcome = MainObserveCli.replay(
            observeLanes, OBSERVE_RUN_ID,
            observeParsed(OBSERVE_RUN_ID, "--view", "console", "--format", "text"),
            captured.out, captured.diagnostics,
        )
        assertEquals(ObserveOutcome.Replayed, outcome)
        assertTrue(OBSERVE_STDOUT_MARKER in captured.text, "stdout bytes were not replayed: ${captured.text}")
        assertTrue(OBSERVE_STDERR_MARKER in captured.text, "stderr bytes were not replayed: ${captured.text}")
        assertFalse(OBSERVE_ECHO_MARKER in captured.text, "the console lane leaked an event: ${captured.text}")
    }

    @Test
    fun `replay on the console lane keeps the named channel apart from the other`() {
        val cases = listOf(
            Triple("stdout", OBSERVE_STDOUT_MARKER, OBSERVE_STDERR_MARKER),
            Triple("stderr", OBSERVE_STDERR_MARKER, OBSERVE_STDOUT_MARKER),
        )
        for ((channel, present, absent) in cases) {
            val captured = ObserveCapturedStreams()
            MainObserveCli.replay(
                observeLanes, OBSERVE_RUN_ID,
                observeParsed(OBSERVE_RUN_ID, "--view", "console", "--format", "text", "--channel", channel),
                captured.out, captured.diagnostics,
            )
            assertTrue(present in captured.text, "named $channel bytes were not replayed: ${captured.text}")
            assertFalse(absent in captured.text, "the other channel leaked into a $channel read: ${captured.text}")
            assertFalse(OBSERVE_ECHO_MARKER in captured.text, "the console lane leaked an event: ${captured.text}")
        }
    }

    @Test
    fun `replay on the event lane delivers the echo event without process output`() {
        val captured = ObserveCapturedStreams()
        val outcome = MainObserveCli.replay(
            observeLanes, OBSERVE_RUN_ID,
            observeParsed(OBSERVE_RUN_ID, "--view", "normal", "--format", "text"),
            captured.out, captured.diagnostics,
        )
        assertEquals(ObserveOutcome.Replayed, outcome)
        assertTrue(OBSERVE_ECHO_MARKER in captured.text, "the echo event was not replayed: ${captured.text}")
        assertFalse(OBSERVE_STDOUT_MARKER in captured.text, "stdout leaked into the event lane: ${captured.text}")
        assertFalse(OBSERVE_STDERR_MARKER in captured.text, "stderr leaked into the event lane: ${captured.text}")
    }
}
