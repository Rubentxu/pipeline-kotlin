package dev.rubentxu.pipeline.v2.sdk.junit.step

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

/**
 * The resources a JUnit report may spend while it is read.
 *
 * A report is data from outside the process, and the parser is the only
 * thing standing between a hostile document and the resources of the step
 * that reads it. This file observes the bounds: a document that crosses
 * one is REFUSED, and the refusal is the typed failure the step already
 * knows how to report.
 */
class JUnitReportParserLimitsTest {

    private val reportPath = "/workspace/target/surefire-reports/TEST-nested.xml"

    private fun parse(xml: String): JUnitReportSummary =
        JUnitReportParser.parse(ByteArrayInputStream(xml.toByteArray()), reportPath)

    /**
     * A document that nests [levels] suites, each one inside the previous.
     *
     * The document is small: the nesting is what a hostile report uses, not
     * the bytes around it.
     */
    private fun nestedSuites(levels: Int): String {
        val open = StringBuilder()
        val close = StringBuilder()
        repeat(levels) {
            open.append("<testsuite>")
            close.insert(0, "</testsuite>")
        }
        return open.append(close).toString()
    }

    @Test
    fun `a report nested deeper than the parser reads is refused`() {
        val failure = assertThrows(JUnitReportParseException::class.java) { parse(nestedSuites(20_000)) }
        assertTrue(failure.message!!.contains(reportPath), failure.message)
    }
}
