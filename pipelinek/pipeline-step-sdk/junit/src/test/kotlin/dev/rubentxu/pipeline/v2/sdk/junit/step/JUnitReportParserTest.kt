package dev.rubentxu.pipeline.v2.sdk.junit.step

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

/**
 * The parser behind the `junit.results` step.
 *
 * The step reads a report a build tool wrote, and the report is data from
 * outside: a CI system, another team's build, an artifact downloaded from a
 * feed. That makes two guarantees worth having, and the module had neither
 * observed.
 *
 * The first is the ordinary one: the totals the step reports are the totals
 * the report declares. A parser that read the wrong attribute, or summed only
 * the first suite of a multi-suite report, would report a green build as red
 * or the other way round.
 *
 * The second is the one that matters for untrusted data: the parser must not
 * let the document reach outside itself. An XML report can declare an
 * external entity, and a parser that resolves it would read a local file or
 * open a connection on behalf of whoever wrote the report. The module hardens
 * against that in two independent ways — the parser refuses any DOCTYPE
 * outright, and an entity resolver that refuses every request — and this file
 * is what keeps that hardening from being an intention.
 *
 * Nothing else observes this parser. The step that calls the parser reads a
 * file, which is not a unit test's business, and no other test in this
 * repository drives that step.
 */
class JUnitReportParserTest {

    private data class SmallSuite(
        val tests: Int? = null,
        val failures: Int? = null,
        val errors: Int? = null,
        val skipped: Int? = null,
        val cases: List<Int> = emptyList(),
        val children: List<SmallSuite> = emptyList(),
    )

    // Four disjoint outcomes: success, failure, error, skipped. Enumerate concrete
    // assignments rather than reproducing the production bounds calculation.
    private fun possibilities(suite: SmallSuite): Set<List<Int>> {
        var detail = setOf(List(4) { outcome -> suite.cases.count { it == outcome } })
        for (child in suite.children) {
            detail = detail.flatMap { left ->
                possibilities(child).map { right -> left.indices.map { left[it] + right[it] } }
            }.toSet()
        }
        return detail.flatMap { observed ->
            val observedCount = observed.sum()
            val total = suite.tests ?: observedCount
            if (total < observedCount) return@flatMap emptyList()
            require(total <= 3) { "small oracle only" }
            fun assignments(remaining: Int): List<List<Int>> = if (remaining == 0) {
                listOf(List(4) { 0 })
            } else {
                assignments(remaining - 1).flatMap { vector ->
                    (0..3).map { outcome -> vector.indices.map { vector[it] + if (it == outcome) 1 else 0 } }
                }
            }
            assignments(total - observedCount).map { extra -> observed.indices.map { observed[it] + extra[it] } }
                .filter { vector ->
                    (suite.failures == null || suite.failures == vector[1]) &&
                        (suite.errors == null || suite.errors == vector[2]) &&
                        (suite.skipped == null || suite.skipped == vector[3])
                }
        }.toSet()
    }

    @Test
    fun `small independent oracle enumerates partial trees and unknown outcomes`() {
        val unknown = SmallSuite(tests = 1)
        assertEquals(4, possibilities(unknown).size)
        assertEquals(setOf(listOf(0, 1, 0, 0)), possibilities(SmallSuite(cases = listOf(1))))
        assertTrue(possibilities(SmallSuite(failures = 1, cases = listOf(0))).isEmpty())
        assertEquals(
            setOf(listOf(1, 1, 0, 0)),
            possibilities(SmallSuite(tests = 2, failures = 1, errors = 0, skipped = 0, cases = listOf(0))),
        )
        val children = listOf(SmallSuite(tests = 1, failures = 0, errors = 0), unknown)
        val parent = SmallSuite(tests = 2, failures = 1, errors = 1, skipped = 0, children = children)
        assertTrue(possibilities(parent).isEmpty())
        assertEquals(setOf(listOf(1, 1, 0, 0)), possibilities(parent.copy(errors = 0)))
        assertEquals(
            setOf(listOf(0, 1, 0, 0)),
            possibilities(SmallSuite(children = listOf(SmallSuite(cases = listOf(1))))),
        )
    }

    @Test
    fun `small trees agree with the independent assignment oracle`() {
        val declarations = listOf(
            SmallSuite(tests = 1),
            SmallSuite(tests = 1, failures = 0, errors = 0),
            SmallSuite(tests = 1, failures = 1),
            SmallSuite(tests = 1, errors = 1),
            SmallSuite(tests = 1, skipped = 1),
        )
        fun xml(suite: SmallSuite): String {
            val attributes = listOf(
                "tests" to suite.tests, "failures" to suite.failures,
                "errors" to suite.errors, "skipped" to suite.skipped,
            ).mapNotNull { (name, value) -> value?.let { " $name=\"$it\"" } }.joinToString("")
            val cases = suite.cases.joinToString("") { outcome ->
                val content = when (outcome) {
                    0 -> ""
                    1 -> "<failure/>"
                    2 -> "<error/>"
                    3 -> "<skipped/>"
                    else -> error("unknown outcome")
                }
                "<testcase>$content</testcase>"
            }
            return "<testsuite$attributes>$cases${suite.children.joinToString("") { xml(it) }}</testsuite>"
        }
        val disagreements = mutableListOf<String>()
        val shapes = declarations.flatMap { left -> declarations.map { right -> listOf(left, right) } } + listOf(
            listOf(SmallSuite(cases = listOf(0)), SmallSuite(tests = 1)),
            listOf(SmallSuite(children = listOf(SmallSuite(cases = listOf(1)))), SmallSuite(tests = 1)),
            listOf(SmallSuite(tests = 2, cases = listOf(0))),
            listOf(SmallSuite(children = listOf(SmallSuite(tests = 1, failures = 0, errors = 0), SmallSuite(tests = 1)))),
        )
        for (children in shapes) {
            for (first in 0..3) for (second in 0..3) {
                val outcomes = listOf(first, second)
                val parent = SmallSuite(
                    tests = 2, failures = outcomes.count { it == 1 }, errors = outcomes.count { it == 2 },
                    skipped = outcomes.count { it == 3 }, children = children,
                )
                val report = xml(parent)
                val expected = possibilities(parent)
                val summary = try { parse(report) } catch (_: JUnitReportParseException) { null }
                if ((summary != null) != expected.isNotEmpty()) {
                    disagreements.add("expected feasible=${expected.isNotEmpty()} $report")
                } else if (summary != null) {
                    val vector = listOf(summary.successful, summary.failures, summary.errors, summary.skipped)
                    if (vector !in expected || summary.tests != vector.sum()) {
                        disagreements.add("published=$vector expected=$expected $report")
                    }
                }
            }
        }
        assertTrue(disagreements.isEmpty(), "${disagreements.size} disagreements; first: ${disagreements.firstOrNull()}")
    }

    @Test
    fun `missing outcome remains unknown even when other declarations exhaust the total`() {
        // The current contract requires an explicit or detail-derived outcome,
        // rather than inferring an omitted attribute from arithmetic alone.
        val unknown = "<testsuite tests=\"1\" failures=\"1\" errors=\"0\"/>"
        assertThrows(JUnitReportParseException::class.java) { parse(unknown) }
        val complete = parse("<testsuite tests=\"1\" failures=\"1\" errors=\"0\" skipped=\"0\"/>")
        assertEquals(listOf(0, 1, 0, 0), listOf(complete.successful, complete.failures, complete.errors, complete.skipped))
        val fromDetail = parse("<testsuite tests=\"1\" failures=\"1\" errors=\"0\"><testcase><failure/></testcase></testsuite>")
        assertEquals(listOf(0, 1, 0, 0), listOf(fromDetail.successful, fromDetail.failures, fromDetail.errors, fromDetail.skipped))
    }

    @Test
    fun `subset bounds handle maximum counters without integer wraparound`() {
        val max = Int.MAX_VALUE
        val result = parse("<testsuite tests=\"$max\" failures=\"$max\" errors=\"0\" skipped=\"0\"/>")
        assertEquals(max, result.failures)
        assertEquals(0, result.successful)
        assertThrows(JUnitReportParseException::class.java) {
            parse("<testsuites><testsuite tests=\"$max\"/><testsuite tests=\"1\"/></testsuites>")
        }
    }

    @Test
    fun `failure policy preserves the parsed summary`() {
        val summary = parse("<testsuite><testcase><failure/></testcase></testsuite>")
        val strict = junitResultsOutcome(summary, true)
        val informational = junitResultsOutcome(summary, false)
        assertTrue(strict.outcome is dev.rubentxu.pipeline.v2.domain.StepOutcome.Failure)
        assertTrue(informational.outcome is dev.rubentxu.pipeline.v2.domain.StepOutcome.Success)
        assertEquals(summary, strict.summary)
        assertEquals(summary, informational.summary)
    }


    @Test
    fun `different outcomes cannot occupy the same unknown testcase`() {
        val children = "<testsuite tests=\"1\" failures=\"0\" errors=\"0\"/><testsuite tests=\"1\"/>"
        val valid = parse("<testsuite tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\">$children</testsuite>")
        assertEquals(1, valid.failures)
        assertThrows(JUnitReportParseException::class.java) {
            parse("<testsuite tests=\"2\" failures=\"1\" errors=\"1\" skipped=\"0\">$children</testsuite>")
        }
    }

    @Test
    fun `multiple children bound each outcome without guessing unknown counts`() {
        for (axis in listOf("failures", "errors", "skipped")) {
            val children = "<testsuite tests=\"1\" $axis=\"0\"/><testsuite tests=\"1\"/>"
            val invalid = "<testsuite tests=\"2\" $axis=\"2\">$children</testsuite>"
            val failure = assertThrows(JUnitReportParseException::class.java) { parse(invalid) }
            assertTrue(failure.message!!.contains(axis))
            val counts = listOf("failures", "errors", "skipped").joinToString(" ") { name ->
                "$name=\"${if (name == axis) 1 else 0}\""
            }
            val valid = "<testsuite tests=\"2\" $counts>$children</testsuite>"
            assertEquals(2, parse(valid).tests)
            val nested = "<testsuites tests=\"2\" $counts><testsuite tests=\"2\">$children</testsuite></testsuites>"
            assertEquals(2, parse(nested).tests)
            val invalidCounts = listOf("failures", "errors", "skipped").joinToString(" ") { name ->
                "$name=\"${if (name == axis) 2 else 0}\""
            }
            val nestedImpossible = "<testsuites tests=\"2\" $invalidCounts><testsuite tests=\"2\">$children</testsuite></testsuites>"
            val nestedFailure = assertThrows(JUnitReportParseException::class.java) { parse(nestedImpossible) }
            assertTrue(nestedFailure.message!!.contains(axis))
        }
    }

    @Test
    fun `complete nested detail agrees on each known outcome axis`() {
        val child = "<testsuite tests=\"1\" failures=\"0\"/>"
        val contradictory = "<testsuite tests=\"1\" failures=\"1\" errors=\"0\" skipped=\"0\">$child</testsuite>"
        val failure = assertThrows(JUnitReportParseException::class.java) { parse(contradictory) }
        assertTrue(failure.message!!.contains("failures"))
        for (axis in listOf("errors", "skipped")) {
            val xml = "<testsuite tests=\"1\" failures=\"0\" $axis=\"1\"><testsuite tests=\"1\" $axis=\"0\"/></testsuite>"
            val mismatch = assertThrows(JUnitReportParseException::class.java) { parse(xml) }
            assertTrue(mismatch.message!!.contains(axis))
        }
        val partial = parse("<testsuite tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\">$child</testsuite>")
        assertEquals(1, partial.failures)
        val unknown = parse("<testsuite tests=\"1\" failures=\"1\" errors=\"0\" skipped=\"0\"><testsuite tests=\"1\"/></testsuite>")
        assertEquals(1, unknown.failures)
    }

    @Test
    fun `unknown summary outcomes are refused unless an ancestor supplies them`() {
        val unknown = assertThrows(JUnitReportParseException::class.java) { parse("<testsuite tests=\"1\"/>") }
        assertTrue(unknown.message!!.contains("unknown"))
        val complete = parse("<testsuite tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\"><testsuite tests=\"1\"/></testsuite>")
        assertEquals(1, complete.successful)
    }

    @Test
    fun `nested summaries must fit their parents outcome totals`() {
        val child = "<testsuite tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\"/>"
        val valid = parse("<testsuite tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\">$child</testsuite>")
        assertEquals(1, valid.successful)
        val unknown = parse("<testsuite tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\"><testsuite tests=\"2\"/></testsuite>")
        assertEquals(1, unknown.failures)
        assertEquals(1, unknown.successful)
        val error = assertThrows(JUnitReportParseException::class.java) {
            parse("<testsuite tests=\"2\" failures=\"2\">$child</testsuite>")
        }
        assertTrue(error.message!!.contains("successful"))
        assertTrue(error.message!!.contains(reportPath))
        assertThrows(JUnitReportParseException::class.java) {
            parse("<testsuites><testsuite tests=\"2147483647\"/><testsuite tests=\"1\"/></testsuites>")
        }
    }

    @Test
    fun `partial testcase outcomes fit within declared totals`() {
        val valid = listOf(
            "<testsuite tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\"><testcase/></testsuite>",
            "<testsuite tests=\"3\" failures=\"1\" errors=\"0\" skipped=\"0\"><testsuite><testcase/></testsuite></testsuite>",
            "<testsuites tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\"><testsuite><testcase/></testsuite></testsuites>",
        )
        valid.forEach { assertEquals(1, parse(it).failed, it) }
        val invalid = listOf(
            "<testsuite tests=\"2\" failures=\"2\"><testcase/></testsuite>",
            "<testsuite tests=\"3\" failures=\"2\" errors=\"1\"><testsuite><testcase/></testsuite></testsuite>",
            "<testsuites tests=\"2\" skipped=\"2\"><testsuite><testcase/></testsuite></testsuites>",
        )
        invalid.forEach { xml ->
            val error = assertThrows(JUnitReportParseException::class.java, { parse(xml) }, xml)
            assertTrue(error.message!!.contains("successful testcases"), error.message)
            assertTrue(error.message!!.contains(reportPath), error.message)
        }
    }

    @Test
    fun `reports reconcile declarations and testcase outcomes without overflowing`() {
        val valid = listOf(
            "<testsuite tests=\"1\"><testcase/></testsuite>" to 0,
            "<testsuite><testcase><failure/></testcase></testsuite>" to 1,
            "<testsuites tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\"/>" to 1,
            "<testsuite><testsuite><testcase><error/></testcase></testsuite></testsuite>" to 1,
        )
        valid.forEach { (xml, failed) -> assertEquals(failed, parse(xml).failed, xml) }
        val invalid = listOf(
            "<testsuite failures=\"1\"><testcase/></testsuite>",
            "<testsuite tests=\"1\" failures=\"1\"><testcase/></testsuite>",
            "<testsuites tests=\"1\" failures=\"1\"><testsuite><testcase/></testsuite></testsuites>",
            "<testsuite tests=\"1\" errors=\"1\"><testsuite><testcase/></testsuite></testsuite>",
            "<testsuite tests=\"1\" skipped=\"1\"><testcase/></testsuite>",
            "<testsuite tests=\"1\" failures=\"2\"/>",
            "<testsuite tests=\"1\" failures=\"0\"><testcase><failure/></testcase></testsuite>",
            "<testsuite failures=\"1\"><testsuite tests=\"2\" failures=\"2\"/></testsuite>",
            "<testsuites tests=\"0\"><testsuite tests=\"1\"/></testsuites>",
            "<testsuites><testsuite tests=\"2147483647\"/><testsuite tests=\"2147483647\"/><testsuite tests=\"3\"/></testsuites>",
            "<testsuite tests=\"2147483647\" failures=\"2147483647\" errors=\"1\"/>",
            "<testsuite><error/></testsuite>",
            "<testsuite><testcase><failure/><error/></testcase></testsuite>",
        )
        invalid.forEach { xml -> assertThrows(JUnitReportParseException::class.java, { parse(xml) }, xml) }
        val contradiction = assertThrows(JUnitReportParseException::class.java) {
            parse("<testsuites tests=\"1\" failures=\"1\"><testsuite><testcase/></testsuite></testsuites>")
        }
        assertTrue(contradiction.message!!.contains("failures contradict complete testcases"))
        assertTrue(contradiction.message!!.contains(reportPath))
    }


    private val reportPath = "/workspace/target/surefire-reports/TEST-suite.xml"

    /** The counter attribute the refusals name. */
    private val counterAttribute = "tests"

    private fun parse(xml: String): JUnitReportSummary =
        JUnitReportParser.parse(ByteArrayInputStream(xml.toByteArray()), reportPath)

    @Test
    fun `a report is summarised with the totals it declares`() {
        val summary = parse(
            """
            <testsuite name="suite" tests="7" failures="2" errors="1" skipped="3" time="1.5">
              <testcase name="a" classname="C"/>
            </testsuite>
            """.trimIndent(),
        )

        assertEquals(7, summary.tests)
        assertEquals(2, summary.failures)
        assertEquals(1, summary.errors)
        assertEquals(3, summary.skipped)
        assertEquals(1.5, summary.durationSeconds)
        assertEquals(reportPath, summary.reportPath)
    }

    @Test
    fun `a report of several suites is summed`() {
        // The wrapper shape a build tool writes when a module runs more than one
        // suite. Counting only the first one would report a fraction of the run.
        val summary = parse(
            """
            <testsuites>
              <testsuite name="first" tests="3" failures="0" errors="0" skipped="0" time="0.5"/>
              <testsuite name="second" tests="4" failures="1" errors="0" skipped="2" time="2.0"/>
            </testsuites>
            """.trimIndent(),
        )

        assertEquals(7, summary.tests)
        assertEquals(1, summary.failures)
        assertEquals(2, summary.skipped)
        assertEquals(2.5, summary.durationSeconds)
    }

    @Test
    fun `a report whose wrapper declares the totals is counted once`() {
        // The aggregated form: the wrapper carries the totals of the whole run
        // and the suite below carries the same totals. The two describe the
        // SAME tests, so adding them reports twice as many tests as the run
        // had — and the step publishes that figure as the outcome.
        val summary = parse(
            """
            <testsuites tests="7" failures="2" errors="1" skipped="3" time="1.5">
              <testsuite name="suite" tests="7" failures="2" errors="1" skipped="3" time="1.5"/>
            </testsuites>
            """.trimIndent(),
        )

        assertEquals(7, summary.tests)
        assertEquals(2, summary.failures)
        assertEquals(1, summary.errors)
        assertEquals(3, summary.skipped)
        assertEquals(1.5, summary.durationSeconds)
    }

    @Test
    fun `a report whose suites are empty is a report with no tests`() {
        // The wrapper with nothing inside it. A build that ran no suite still
        // published a report, and the report says the run had no tests — which
        // is not the same as the document being unreadable. Refusing it would
        // turn a build with no tests into a broken step.
        val summary = parse("""<testsuites/>""")

        assertEquals(0, summary.tests)
        assertEquals(0, summary.failures)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.skipped)
    }

    @Test
    fun `a report that declares its totals only in the wrapper keeps them`() {
        // The wrapper with nothing inside it and its own totals. Dropping them
        // would turn a report that declares two failures into a report with no
        // tests and no failures, and the step would call a red run green.
        val summary = parse(
            """<testsuites tests="7" failures="2" errors="1" skipped="3" time="1.5"/>""",
        )

        assertEquals(7, summary.tests)
        assertEquals(2, summary.failures)
        assertEquals(1, summary.errors)
        assertEquals(3, summary.skipped)
        assertEquals(1.5, summary.durationSeconds)
    }

    @Test
    fun `a report that declares a doctype is refused`() {
        // The XXE case. A report that names an external entity must not be
        // parsed at all, because the moment the parser accepts the declaration
        // it has already agreed to resolve it. The entity here points at a
        // local file: a parser that resolved it would read the file and put
        // its content in the summary.
        val hostile = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE testsuite [<!ENTITY secret SYSTEM "file:///etc/passwd">]>
            <testsuite name="hostile" tests="1" failures="0" errors="0" skipped="0" time="0.1">
              <testcase name="&secret;" classname="C"/>
            </testsuite>
        """.trimIndent()

        val failure = assertThrows(JUnitReportParseException::class.java) { parse(hostile) }

        assertTrue(
            failure.message?.contains("DOCTYPE") == true,
            "the refusal did not name the declaration it refused: ${failure.message}",
        )
    }

    @Test
    fun `a malformed report is refused with a typed failure`() {
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("<testsuite name=\"broken\" tests=\"1\"")
        }

        assertTrue(
            failure.message?.contains(reportPath) == true,
            "the refusal did not name the report: ${failure.message}",
        )
    }

    @Test
    fun `a document that is not a report is refused`() {
        // A report that parsed as an empty one would tell the caller that the
        // build ran no tests, which is a claim about the build and not about the
        // file.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("<html><body>not a report</body></html>")
        }

        assertTrue(
            failure.message?.contains("testsuite") == true,
            "the refusal did not say what it expected: ${failure.message}",
        )
    }

    @Test
    fun `a document whose root is not a report is refused even when it carries a suite`() {
        // The ROOT is what makes a document a report. A wrapper the parser does
        // not know, holding a suite somewhere inside, is not a JUnit report: the
        // totals it would publish are a claim about a document nobody agreed to
        // read as one, and the step publishes them as the outcome of a run.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("""<report><testsuite name="suite" tests="7"/></report>""")
        }

        assertTrue(
            failure.message?.contains("<report>") == true,
            "the refusal did not name the root it found: ${failure.message}",
        )
        assertTrue(
            failure.message?.contains(reportPath) == true,
            "the refusal did not name the report: ${failure.message}",
        )
    }

    @Test
    fun `a suite nested in another suite is counted once`() {
        // The parent declares the totals of its whole subtree; the nested suite
        // is a PART of that subtree. Adding the two reports twice the tests the
        // run had, and the step publishes that figure as the outcome of the run.
        val summary = parse(
            """
            <testsuite name="parent" tests="7" failures="1" errors="0" skipped="2" time="2.0">
              <testsuite name="child" tests="2" failures="0" errors="0" skipped="0" time="0.5"/>
            </testsuite>
            """.trimIndent(),
        )

        assertEquals(7, summary.tests)
        assertEquals(1, summary.failures)
        assertEquals(2, summary.skipped)
        assertEquals(2.0, summary.durationSeconds)
    }

    @Test
    fun `a suite takes what it declares and what its nested suites leave out`() {
        // Missing axes are filled by nested suites without counting them twice.
        val summary = parse(
            """
            <testsuite name="parent" failures="2" errors="0" skipped="0">
              <testsuite name="child" tests="2" failures="2" time="0.5"/>
            </testsuite>
            """.trimIndent(),
        )

        assertEquals(2, summary.tests)
        assertEquals(2, summary.failures)
        assertEquals(0, summary.errors)
        assertEquals(0.5, summary.durationSeconds)
    }

    @Test
    fun `a report that declares a negative counter is refused`() {
        // A negative count is not a run with no tests: it is a document that
        // says something impossible. Reading it as a zero publishes a count
        // the report never declared.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="-3" failures="0" errors="0" skipped="0" time="1.0"/>""")
        }

        assertTrue(
            failure.message?.contains(counterAttribute) == true,
            "the refusal did not name the attribute: ${failure.message}",
        )
        assertTrue(
            failure.message?.contains("-3") == true,
            "the refusal did not name the value: ${failure.message}",
        )
    }

    @Test
    fun `a report that declares a duration that is not finite is refused`() {
        // A duration that is not a number of seconds is not a duration, and a
        // NaN that reaches the summary turns every comparison against it into
        // a comparison that is never true.
        val nan = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="1" failures="0" errors="0" skipped="0" time="NaN"/>""")
        }

        assertTrue(
            nan.message?.contains("time") == true,
            "the refusal did not name the attribute: ${nan.message}",
        )
        assertTrue(
            nan.message?.contains("NaN") == true,
            "the refusal did not name the value: ${nan.message}",
        )

        val infinite = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="1" failures="0" errors="0" skipped="0" time="Infinity"/>""")
        }

        assertTrue(
            infinite.message?.contains("Infinity") == true,
            "the refusal did not name the value: ${infinite.message}",
        )
    }

    @Test
    fun `a report that declares a counter too large to be a count is refused`() {
        // A counter that does not fit in a whole number is not a count of
        // zero: it is a count the parser could not read, and reading it as
        // zero turns a report it cannot understand into a green run.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="99999999999999" failures="0" errors="0" skipped="0" time="1.0"/>""")
        }

        assertTrue(
            failure.message?.contains(counterAttribute) == true,
            "the refusal did not name the attribute: ${failure.message}",
        )
        assertTrue(
            failure.message?.contains("99999999999999") == true,
            "the refusal did not name the value: ${failure.message}",
        )
    }

    @Test
    fun `a report that declares a counter that is not a number is refused`() {
        // The same silence, spelled differently: a counter the parser cannot
        // read is not a counter of zero.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="many" failures="0" errors="0" skipped="0" time="1.0"/>""")
        }

        assertTrue(
            failure.message?.contains(counterAttribute) == true,
            "the refusal did not name the attribute: ${failure.message}",
        )
        assertTrue(
            failure.message?.contains("many") == true,
            "the refusal did not name the value: ${failure.message}",
        )
    }

    @Test
    fun `a wrapper that is not the root of the report is refused`() {
        // The wrapper carries the totals of the whole run, so it belongs at the
        // root and nowhere else. A wrapper inside a suite would declare a
        // second, competing total for the same run.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="1"><testsuites tests="1"/></testsuite>""")
        }

        assertTrue(
            failure.message?.contains("testsuites") == true,
            "the refusal did not name the element it refused: ${failure.message}",
        )
    }

    @Test
    fun `a report that declares an empty counter declares nothing`() {
        // An attribute with no value carries no information about the run: it
        // is not a count of zero, it is the absence of a count. The parser
        // reads it as the absence, and the axis it leaves open is filled by
        // whatever the rest of the document declares.
        val failure = assertThrows(JUnitReportParseException::class.java) {
            parse("""<testsuite name="suite" tests="" failures="1" errors="0" skipped="0" time="1.0"/>""")
        }
        assertTrue(failure.message!!.contains("exceed tests"))
    }
}
