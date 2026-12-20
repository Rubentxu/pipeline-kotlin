package dev.rubentxu.pipeline.v2.sdk.junit.step

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * The resources a JUnit report may spend while it is read.
 *
 * A report is data from outside the process, and the parser is the only
 * thing standing between a hostile document and the resources of the step
 * that reads it. Four bounds hold the document while it is read: the
 * nesting, the number of elements, the characters of text and the bytes.
 *
 * A document that crosses one is REFUSED, and the refusal is the typed
 * failure the step already knows how to report — never a summary that
 * describes a document the parser did not finish reading, and never an
 * Error that escapes as if the process had failed.
 */
class JUnitReportParserLimitsTest {

    private val reportPath = "/reports/nested.xml"

    private fun parse(xml: String, limits: JUnitParseLimits = JUnitParseLimits()): JUnitReportSummary =
        JUnitReportParser.parse(ByteArrayInputStream(xml.toByteArray()), reportPath, limits)

    /**
     * A document that nests [levels] suites, each one inside the previous.
     *
     * The nesting is what a hostile report uses; the bytes around it are
     * not what makes it expensive.
     */
    private fun nestedSuites(levels: Int): String {
        val open = StringBuilder()
        val close = StringBuilder()
        repeat(levels) {
            open.append("<testsuite>")
            close.append("</testsuite>")
        }
        return open.append(close).toString()
    }

    /** A suite that declares [cases] cases, one element each. */
    private fun suiteWithCases(cases: Int): String =
        "<testsuite tests=\"$cases\" failures=\"0\" errors=\"0\" skipped=\"0\">" +
            "<testcase/>".repeat(cases) +
            "</testsuite>"

    /** A suite that declares one case carrying [characters] characters of text. */
    private fun suiteWithText(characters: Int): String =
        "<testsuite tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\">" +
            "<testcase>" + "x".repeat(characters) + "</testcase>" +
            "</testsuite>"

    /**
     * A suite holding [elements] elements the schema does not name, which
     * the parser counts and ignores.
     */
    private fun suiteWithElements(elements: Int): String =
        "<testsuite>" + "<a/>".repeat(elements) + "</testsuite>"

    /**
     * A stream that yields a well-formed report of exactly [totalBytes]
     * bytes whose body is whitespace.
     *
     * The whitespace is formatting, so it is not counted as text, and the
     * stream costs no memory: a report of ten megabytes is a fixture, not
     * a file this test writes.
     *
     * A report of this shape needs its head and its tail to be well
     * formed, so the fixture refuses a size that cannot hold both: a
     * stream shorter than that is not a report, and a test that built one
     * would be measuring a malformed document instead of the budget.
     */
    private class WhitespaceReport(private val totalBytes: Int) : InputStream() {
        private val head = "<testsuite tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\">".toByteArray()
        private val tail = "</testsuite>".toByteArray()
        private var position = 0

        init {
            require(totalBytes >= head.size + tail.size) {
                "a report of this shape needs at least ${head.size + tail.size} bytes, not $totalBytes"
            }
        }

        override fun read(): Int {
            if (position >= totalBytes) return -1
            val byte = when {
                position < head.size -> head[position].toInt()
                position < totalBytes - tail.size -> ' '.code
                else -> tail[position - (totalBytes - tail.size)].toInt()
            }
            position++
            return byte
        }
    }

    @Test
    fun `a report nested deeper than the shipped depth bound is refused while it is read`() {
        val bound = JUnitParseLimits.DEFAULT_MAX_DEPTH
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse(nestedSuites(bound + 1))
        }
        assertTrue(failure.message!!.contains("nests deeper than $bound elements"), failure.message)
        assertTrue(failure.message!!.contains(reportPath), failure.message)
    }

    @Test
    fun `a report nested exactly at the shipped depth bound is read`() {
        val summary = parse(nestedSuites(JUnitParseLimits.DEFAULT_MAX_DEPTH))
        assertEquals(0, summary.tests)
    }

    @Test
    fun `a report nested deeper than the stack could hold is refused while it is read`() {
        // The nesting a hostile report uses is deep enough to exhaust the
        // stack of the process that summarises the tree. The bound refuses
        // it WHILE it is read, so the refusal is the documented one and
        // not the Error that says the process could not hold the document.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse(nestedSuites(20_000))
        }
        assertTrue(failure.message!!.contains("nests deeper than"), failure.message)
        assertFalse(failure.message!!.contains("stack"), failure.message)
    }

    @Test
    fun `a report with more elements than the element budget is refused while it is read`() {
        val limits = JUnitParseLimits(maxBytes = 10_000, maxDepth = 100, maxElements = 6, maxTextChars = 1_000)
        val failure = assertThrows(JUnitReportParseException::class.java) { parse(suiteWithCases(6), limits) }
        assertTrue(failure.message!!.contains("holds more than 6 elements"), failure.message)
        assertTrue(failure.message!!.contains(reportPath), failure.message)
    }

    @Test
    fun `a report with exactly the element budget is read`() {
        val limits = JUnitParseLimits(maxBytes = 10_000, maxDepth = 100, maxElements = 6, maxTextChars = 1_000)
        val summary = parse(suiteWithCases(5), limits)
        assertEquals(5, summary.tests)
    }

    @Test
    fun `a report that floods elements is refused by the shipped element bound`() {
        val bound = JUnitParseLimits().maxElements
        val failure = assertThrows(JUnitReportParseException::class.java) { parse(suiteWithElements(bound)) }
        assertTrue(failure.message!!.contains("holds more than $bound elements"), failure.message)
    }

    @Test
    fun `a report within the shipped element bound is read`() {
        val bound = JUnitParseLimits().maxElements
        val summary = parse(suiteWithElements(bound - 1))
        assertEquals(0, summary.tests)
    }

    @Test
    fun `a report with more text than the text budget is refused while it is read`() {
        val limits = JUnitParseLimits(maxBytes = 10_000, maxDepth = 100, maxElements = 100, maxTextChars = 16)
        val failure = assertThrows(JUnitReportParseException::class.java) { parse(suiteWithText(17), limits) }
        assertTrue(failure.message!!.contains("carries more than 16 characters of text"), failure.message)
    }

    @Test
    fun `a report with exactly the text budget is read`() {
        val limits = JUnitParseLimits(maxBytes = 10_000, maxDepth = 100, maxElements = 100, maxTextChars = 16)
        val summary = parse(suiteWithText(16), limits)
        assertEquals(1, summary.tests)
    }

    @Test
    fun `a report that carries more text than the shipped text bound is refused`() {
        val bound = JUnitParseLimits().maxTextChars
        val failure = assertThrows(JUnitReportParseException::class.java) { parse(suiteWithText(bound.toInt() + 1)) }
        assertTrue(failure.message!!.contains("carries more than $bound characters of text"), failure.message)
    }

    @Test
    fun `a report within the shipped text bound is read`() {
        val bound = JUnitParseLimits().maxTextChars
        val summary = parse(suiteWithText(bound.toInt()))
        assertEquals(1, summary.tests)
    }

    @Test
    fun `a report with more bytes than the byte budget is refused while it is read`() {
        val limits = JUnitParseLimits(maxBytes = 100, maxDepth = 100, maxElements = 100, maxTextChars = 100)
        val failure = assertThrows(JUnitReportParseException::class.java) {
            JUnitReportParser.parse(WhitespaceReport(101), reportPath, limits)
        }
        assertTrue(failure.message!!.contains("reads more than 100 bytes"), failure.message)
        assertTrue(failure.message!!.contains(reportPath), failure.message)
    }

    @Test
    fun `a report of exactly the byte budget is read`() {
        val limits = JUnitParseLimits(maxBytes = 100, maxDepth = 100, maxElements = 100, maxTextChars = 100)
        val summary = JUnitReportParser.parse(WhitespaceReport(100), reportPath, limits)
        assertEquals(1, summary.tests)
    }

    @Test
    fun `a report that reads more bytes than the shipped byte bound is refused`() {
        val bound = JUnitParseLimits.DEFAULT_MAX_BYTES
        val failure = assertThrows(JUnitReportParseException::class.java) {
            JUnitReportParser.parse(WhitespaceReport((bound + 1).toInt()), reportPath)
        }
        assertTrue(failure.message!!.contains("reads more than $bound bytes"), failure.message)
    }

    @Test
    fun `a report of exactly the shipped byte bound is read`() {
        val bound = JUnitParseLimits.DEFAULT_MAX_BYTES
        val summary = JUnitReportParser.parse(WhitespaceReport(bound.toInt()), reportPath)
        assertEquals(1, summary.tests)
    }

    @Test
    fun `the depth budget does not follow the byte budget`() {
        val limits = JUnitParseLimits(maxBytes = 10_000)
        // The nesting is its own bound: a report that nests too deep is
        // refused even when the bytes are plentiful, because the stack
        // that would carry the nesting is not measured in bytes.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse(nestedSuites(JUnitParseLimits.DEFAULT_MAX_DEPTH + 1), limits)
        }
        assertTrue(
            failure.message!!.contains("nests deeper than ${JUnitParseLimits.DEFAULT_MAX_DEPTH} elements"),
            failure.message,
        )
        val summary = parse(nestedSuites(JUnitParseLimits.DEFAULT_MAX_DEPTH), limits)
        assertEquals(0, summary.tests)
    }

    @Test
    fun `a budget that is not positive is refused`() {
        assertThrows(IllegalArgumentException::class.java) { JUnitParseLimits(maxBytes = 0L) }
        assertThrows(IllegalArgumentException::class.java) { JUnitParseLimits(maxDepth = 0) }
        assertThrows(IllegalArgumentException::class.java) { JUnitParseLimits(maxElements = 0) }
        assertThrows(IllegalArgumentException::class.java) { JUnitParseLimits(maxTextChars = 0L) }
    }
}
