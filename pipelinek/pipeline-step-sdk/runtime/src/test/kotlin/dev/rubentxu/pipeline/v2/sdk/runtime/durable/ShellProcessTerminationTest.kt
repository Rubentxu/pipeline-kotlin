package dev.rubentxu.pipeline.v2.sdk.runtime.durable

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reading of `/proc/<pid>/stat` that the shared termination authority discovers processes by.
 *
 * **The guarantee.** The group, session and start time are read from the fields the kernel
 * numbers 5, 6 and 22, counted from the last closing parenthesis of the command name — a name
 * that may itself contain spaces and parentheses. A line too short, or with a non-numeric value
 * where a number is required, is never read as a process at all.
 *
 * **The observable capacity it serves.** Discovery by session membership, and the start-time
 * identity that keeps a recycled pid from being signalled, both stand on these three fields: an
 * off-by-one here would discover the wrong session and call a foreign process the same process.
 *
 * **Why this instrument and not another.** The parse is a pure function of one line of text, so
 * the cheapest instrument that can fail is a call to it with a line whose every field is known.
 * What the real `/proc` of a real child reports is observed by the process rows, not here.
 *
 * **What this does not freeze.** That the kernel keeps the numbering this reads, and that the
 * live rows' preconditions read the same fields on real processes.
 */
class ShellProcessTerminationTest {

    @Test
    fun `the group session and start time are read from their kernel fields`() {
        val parsed = ShellProcessTermination.parseProcStat(4242L, statLine(state = "R", pgrp = "200", session = "300", startTime = "987654"))

        assertEquals(4242L, parsed?.pid, "the parsed process is not the pid the line was read from")
        assertEquals('R', parsed?.state, "the state is not field 3")
        assertEquals(200L, parsed?.processGroupId, "the group is not field 5")
        assertEquals(300L, parsed?.sessionId, "the session is not field 6")
        assertEquals(987654L, parsed?.startTimeTicks, "the start time is not field 22")
    }

    @Test
    fun `a command name with spaces and parentheses does not shift the fields`() {
        val text = "4242 (my (odd) proc) " + tailFields(state = "S", pgrp = "11", session = "12", startTime = "34")

        val parsed = ShellProcessTermination.parseProcStat(4242L, text)

        assertEquals('S', parsed?.state, "the state was read from inside the command name")
        assertEquals(11L, parsed?.processGroupId, "the group was read from inside the command name")
        assertEquals(12L, parsed?.sessionId, "the session was read from inside the command name")
        assertEquals(34L, parsed?.startTimeTicks, "the start time was read from inside the command name")
    }

    @Test
    fun `a line without a closing parenthesis is not a process`() {
        assertNull(
            ShellProcessTermination.parseProcStat(4242L, "4242 no-parens R 100 200 300"),
            "a line with no command name was read as a process",
        )
    }

    @Test
    fun `a line too short to hold the start time is not a process`() {
        assertNull(
            ShellProcessTermination.parseProcStat(4242L, "4242 (sleep) R 100 200 300 0 0"),
            "a line without the start-time field was read as a process",
        )
    }

    @Test
    fun `a non-numeric session is not a process`() {
        assertNull(
            ShellProcessTermination.parseProcStat(4242L, statLine(state = "R", pgrp = "200", session = "many", startTime = "987654")),
            "a line whose session is not a number was read as a process, and discovery would read it as some session",
        )
    }

    @Test
    fun `an outcome with no survivors is gone and with survivors is not`() {
        assertTrue(
            ShellProcessTermination.TerminationOutcome(signaledPids = listOf(7L), survivorPids = emptyList()).allGone(),
            "a sweep with no survivors was read as a survivor",
        )
        assertFalse(
            ShellProcessTermination.TerminationOutcome(signaledPids = listOf(7L), survivorPids = listOf(9L)).allGone(),
            "a sweep with a survivor was read as complete",
        )
    }

    /** One stat line whose fields after the command name are known at every index. */
    private fun statLine(state: String, pgrp: String, session: String, startTime: String): String =
        "4242 (sleep) " + tailFields(state = state, pgrp = pgrp, session = session, startTime = startTime)

    /**
     * The fields that follow the command name: state (3) at index 0, ppid (4) at 1, pgrp (5) at 2,
     * session (6) at 3, filler up to starttime (22) at index 19, then fields the parse never reads.
     */
    private fun tailFields(state: String, pgrp: String, session: String, startTime: String): String {
        val fields = mutableListOf(state, "100", pgrp, session)
        repeat(15) { fields += "0" }
        fields += startTime
        fields += listOf("4096", "0")
        return fields.joinToString(" ")
    }
}
