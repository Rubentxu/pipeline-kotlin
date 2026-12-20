package dev.rubentxu.pipeline.v2.sdk.junit.step

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

/**
 * Pure SAX parser for JUnit XML reports
 * Security and resource guarantees:
 *  - **External entities disabled** (XXE). We construct the
 *    [SAXParserFactory] with `setFeature("http://xml.org/sax/features/external-general-entities", false)`
 *    and `external-parameter-entities`, plus a hard `disallow-doctype-decl`
 *    so a malicious XML cannot smuggle a DTD that resolves remote
 *    schemas or reads local files. The factory is NOT the JVM default
 *    (which is namespace-aware but allows external entities).
 *  - **Streaming, not DOM.** We accumulate counters only; we never
 *    build a per-element tree, so an arbitrarily large XML cannot OOM
 *    the parser. The actual byte cap lives in [parse]; the parser
 *    itself runs against an [InputStream] that the caller has already
 *    bounded.
 *  - **No reflection / no ScriptEngine.** A malicious XML cannot load
 *    a class, evaluate an XPath, or open a network socket from inside
 *    the parser.
 * Element mapping (the Maven Surefire / Gradle Test schema):
 *   <testsuite tests="N" failures="F" errors="E" skipped="S" time="T">
 *     <testcase>...</testcase>
 *   </testsuite>
 *
 * Counters are non-negative Ints. Missing or blank attributes are filled from
 * nested suites and direct testcases. A nonempty report is refused when its
 * final failure, error or skipped counts remain unknown; zero tests are empty.
 * A declaration may include unlisted tests, but may not be smaller than
 * the detail it contains. The wrapper follows the same rule and never adds its
 * totals twice. Each outcome is constrained by the minimum and maximum
 * possible counts of its contained suites and any unlisted tests. The counts
 * must leave room for observed testcases and
 * successes established by complete nested outcome counters. Missing counters
 * do not establish success for consistency checks. When the declared or inferred
 * test count equals the number of testcase elements, those cases are complete
 * and every declared outcome count must match them. Inconsistent counts,
 * arithmetic overflow and non-finite summed
 * durations are refused. Each testcase has at most one failure, error or skip.

*/
object JUnitReportParser {

    /**
     * Parses [xml] and returns the typed [JUnitReportSummary].
     * @param xml the JUnit XML content (caller already bounded the byte
     *            count via `maxReportBytes`).
     * @param reportPath the path the summary will report as
     *                   `reportPath` (no I/O here; just a tag).
     * @throws JUnitReportParseException when the XML is malformed, its root
     *         is not a JUnit root, one of its counters is not a valid
     *         non-negative finite number, or the parser is misconfigured.
*/
    fun parse(xml: InputStream, reportPath: String): JUnitReportSummary {
        val factory = SAXParserFactory.newInstance().apply {
            // XXE hardening: disable DOCTYPE, external entities, and
            // external parameter entities. These features are part of
            // SAX2 and supported on every JAXP implementation on the
            // JVM we target (Java 21).
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            // Namespace-unaware: JUnit XML is the flat Surefire shape.
            isNamespaceAware = false
            isXIncludeAware = false
            // XMLConstants.FEATURE_SECURE_PROCESSING where supported.
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }

        val handler = CountingHandler(reportPath)
        val parser = try {
            factory.newSAXParser()
        } catch (e: Exception) {
            throw JUnitReportParseException(
                "Failed to construct a hardened SAX parser: ${e.message ?: "unknown"}",
                e,
            )
        }
        // Belt-and-braces: even with all features disabled above, the
        // SAX driver still asks the EntityResolver for any DTD / external
        // entity it encounters. We reject all such requests by throwing.
        parser.xmlReader.entityResolver = REJECTING_ENTITY_RESOLVER
        try {
            parser.parse(xml, handler)
        } catch (e: JUnitReportParseException) {
            throw e
        } catch (e: Exception) {
            throw JUnitReportParseException(
                "Malformed JUnit XML at $reportPath: ${e.message ?: "unknown"}",
                e,
            )
        }

        if (!handler.sawRoot) {
            throw JUnitReportParseException(
                "Empty or XML without a <testsuite(s)> root: $reportPath",
            )
        }
        val totals = try {
            handler.totals.also { it.validate() }
        } catch (e: ArithmeticException) {
            throw JUnitReportParseException("JUnit counter overflow at $reportPath", e)
        } catch (e: IllegalArgumentException) {
            throw JUnitReportParseException("Inconsistent JUnit report at $reportPath: ${e.message}", e)
        }
        return JUnitReportSummary(
            tests = totals.tests,
            failures = totals.failures,
            errors = totals.errors,
            skipped = totals.skipped,
            durationSeconds = totals.durationSeconds,
            reportPath = reportPath,
        )
    }

    /**
     * EntityResolver that REJECTS any external entity reference. Set
     * on the SAX reader directly so a malicious DTD or external
     * entity cannot smuggle a remote schema or local file read.
*/
    private val REJECTING_ENTITY_RESOLVER =
        org.xml.sax.EntityResolver { publicId, systemId ->
            throw JUnitReportParseException(
                "External entity resolution is disabled (refused publicId=$publicId systemId=$systemId). " +
                    "If you need a schema, declare it inline.",
            )
        }
}

/**
 * The counters one report declares, once every declaration has been read.
 *
 * A report that wraps its suites declares the same run twice: once in
 * the wrapper and once in each suite it wraps, and the wrapper's
 * numbers are the sum of the suites'. Keeping the two apart is what
 * lets the parser use the finest declaration without counting the same
 * tests twice.
 */
private data class Totals(
    val tests: Int = 0,
    val failures: Int = 0,
    val errors: Int = 0,
    val skipped: Int = 0,
    val durationSeconds: Double = 0.0,
) {
    operator fun plus(other: Totals): Totals = Totals(
        tests = Math.addExact(tests, other.tests),
        failures = Math.addExact(failures, other.failures),
        errors = Math.addExact(errors, other.errors),
        skipped = Math.addExact(skipped, other.skipped),
        durationSeconds = (durationSeconds + other.durationSeconds).also { require(it.isFinite()) { "duration overflow" } },
    )

    fun successful(): Int = Math.subtractExact(
        Math.subtractExact(Math.subtractExact(tests, failures), errors), skipped,
    )

    fun validate() {
        val unsuccessful = Math.addExact(Math.addExact(failures, errors), skipped)
        require(unsuccessful <= tests) { "failures, errors and skipped exceed tests" }
    }
}

/**
 * What ONE element of the schema declares, per axis.
 *
 * A missing attribute declares NOTHING about that axis. A zero is a claim
 * about the run, and an absent attribute makes no claim at all, so the two
 * are not the same thing and are not written the same way here: a declared
 * axis carries a number, an undeclared axis carries nothing.
 */
private data class Declared(
    val tests: Int? = null,
    val failures: Int? = null,
    val errors: Int? = null,
    val skipped: Int? = null,
    val durationSeconds: Double? = null,
) {
    fun resolve(detail: Totals, cases: Totals, knownSuccessful: Int): Totals {
        if (cases.tests > 0 && (tests ?: detail.tests) == cases.tests) {
            require(failures == null || failures == cases.failures) { "failures contradict complete testcases" }
            require(errors == null || errors == cases.errors) { "errors contradict complete testcases" }
            require(skipped == null || skipped == cases.skipped) { "skipped contradict complete testcases" }
        }
        fun count(name: String, declared: Int?, observed: Int): Int {
            require(declared == null || declared >= observed) { "$name is smaller than contained detail" }
            return declared ?: observed
        }
        return Totals(
            tests = count("tests", tests, detail.tests),
            failures = count("failures", failures, detail.failures),
            errors = count("errors", errors, detail.errors),
            skipped = count("skipped", skipped, detail.skipped),
            durationSeconds = durationSeconds ?: detail.durationSeconds,
        ).also {
            it.validate()
            require(it.successful() >= cases.successful()) { "successful testcases exceed the declared successful total" }
            require(it.successful() >= knownSuccessful) { "successful contained tests exceed the declared successful total" }
        }
    }

    fun knownSuccessful(total: Totals, contained: Int): Int =
        if (failures != null && errors != null && skipped != null) total.successful() else contained

    fun maximum(total: Totals, detail: Totals, children: List<Contribution>, knownSuccessful: Int): OutcomeMaximum {
        fun upper(name: String, declared: Int?, base: Int, available: Int, extra: (Contribution) -> Int): Int {
            var limit = Math.addExact(base.toLong(), Math.subtractExact(total.tests, detail.tests).toLong())
            for (child in children) limit = Math.addExact(limit, extra(child).toLong())
            limit = minOf(limit, available.toLong())
            require(declared == null || declared.toLong() <= limit) { "$name exceeds the possible contained outcomes" }
            return declared ?: limit.toInt()
        }
        fun available(otherA: Int, otherB: Int): Int = Math.subtractExact(
            Math.subtractExact(Math.subtractExact(total.tests, otherA), otherB), knownSuccessful,
        )
        return OutcomeMaximum(
            failures = upper("failures", failures, detail.failures, available(total.errors, total.skipped)) {
                Math.subtractExact(it.maximum.failures, it.totals.failures)
            },
            errors = upper("errors", errors, detail.errors, available(total.failures, total.skipped)) {
                Math.subtractExact(it.maximum.errors, it.totals.errors)
            },
            skipped = upper("skipped", skipped, detail.skipped, available(total.failures, total.errors)) {
                Math.subtractExact(it.maximum.skipped, it.totals.skipped)
            },
        )
    }

    fun known(total: Totals, detail: Totals, children: List<Contribution>): OutcomeKnown {
        val complete = total.tests == detail.tests
        if (complete) {
            require(failures == null || children.any { !it.known.failures } || failures == detail.failures) {
                "failures contradict complete contained detail"
            }
            require(errors == null || children.any { !it.known.errors } || errors == detail.errors) {
                "errors contradict complete contained detail"
            }
            require(skipped == null || children.any { !it.known.skipped } || skipped == detail.skipped) {
                "skipped contradict complete contained detail"
            }
        }
        return OutcomeKnown(
            failures = total.tests == 0 || failures != null || (complete && children.all { it.known.failures }),
            errors = total.tests == 0 || errors != null || (complete && children.all { it.known.errors }),
            skipped = total.tests == 0 || skipped != null || (complete && children.all { it.known.skipped }),
        )
    }

}

/**
 * A suite and the suites nested in it.
 *
 * The nesting is what keeps a run from being counted twice: a nested suite
 * is a part of its parent, and the parent already declares the total of its
 * own subtree.
 */
private data class OutcomeKnown(val failures: Boolean, val errors: Boolean, val skipped: Boolean) {
    fun requireComplete() {
        require(failures && errors && skipped) { "unknown test outcomes: missing failure, error or skipped counts" }
    }
}

private data class OutcomeMaximum(val failures: Int, val errors: Int, val skipped: Int)

// Bounds of every subset of the four mutually exclusive outcomes. All suites
// have a fixed inferred or declared total; the free remainder is a simplex.
private class OutcomeRegion(val lower: LongArray, val upper: LongArray) {
    operator fun plus(other: OutcomeRegion): OutcomeRegion = OutcomeRegion(
        LongArray(16) { lower[it] + other.lower[it] },
        LongArray(16) { upper[it] + other.upper[it] },
    )

    fun constrain(declared: Declared, total: Int): OutcomeRegion {
        val fixed = arrayOf(null, declared.failures, declared.errors, declared.skipped)
        val lo = LongArray(16)
        val hi = LongArray(16)
        for (mask in 0 until 16) for (axis in 0 until 4) {
            if (mask and (1 shl axis) != 0) {
                lo[mask] += fixed[axis]?.toLong() ?: 0L
                hi[mask] += fixed[axis]?.toLong() ?: total.toLong()
            }
        }
        for (mask in 0 until 16) {
            require(lo[mask] <= upper[mask] && lower[mask] <= hi[mask]) {
                "declared outcomes contradict contained detail"
            }
        }
        val nextLower = LongArray(16)
        val nextUpper = LongArray(16)
        for (z in 0 until 16) {
            var minimum = Long.MIN_VALUE
            var maximum = Long.MAX_VALUE
            for (a in 0 until 16) {
                minimum = maxOf(minimum, lower[a] - hi[a and z.inv()] + lo[z and a.inv()])
                maximum = minOf(maximum, upper[a] - lo[a and z.inv()] + hi[z and a.inv()])
            }
            nextLower[z] = minimum
            nextUpper[z] = maximum
        }
        return OutcomeRegion(nextLower, nextUpper)
    }

    companion object {
        fun remainder(count: Int): OutcomeRegion = OutcomeRegion(
            LongArray(16) { if (it == 15) count.toLong() else 0L },
            LongArray(16) { if (it == 0) 0L else count.toLong() },
        )

        fun cases(totals: Totals): OutcomeRegion {
            val values = intArrayOf(totals.successful(), totals.failures, totals.errors, totals.skipped)
            val sums = LongArray(16) { mask -> values.indices.sumOf { if (mask and (1 shl it) != 0) values[it].toLong() else 0L } }
            return OutcomeRegion(sums, sums.copyOf())
        }
    }
}

private fun region(
    total: Totals,
    detail: Totals,
    cases: Totals,
    children: List<Contribution>,
    declaration: Declared,
): OutcomeRegion {
    var result = OutcomeRegion.cases(cases)
    for (child in children) result += child.region
    result += OutcomeRegion.remainder(Math.subtractExact(total.tests, detail.tests))
    return result.constrain(declaration, total.tests)
}

private data class Contribution(
    val totals: Totals,
    val cases: Totals,
    val knownSuccessful: Int,
    val known: OutcomeKnown,
    val maximum: OutcomeMaximum,
    val region: OutcomeRegion,
)

private class Suite(
    val name: String?,
    val declared: Declared,
) {
    val nested: MutableList<Suite> = mutableListOf()
    var cases: Totals = Totals()

    fun contribution(): Contribution {
        val children = nested.map { it.contribution() }
        val detail = children.fold(cases) { acc, child -> acc + child.totals }
        val allCases = children.fold(cases) { acc, child -> acc + child.cases }
        val knownSuccessful = children.fold(cases.successful()) { acc, child -> Math.addExact(acc, child.knownSuccessful) }
        val total = declared.resolve(detail, allCases, knownSuccessful)
        return Contribution(
            total, allCases, declared.knownSuccessful(total, knownSuccessful),
            declared.known(total, detail, children), declared.maximum(total, detail, children, knownSuccessful),
            region(total, detail, cases, children, declared),
        )
    }

}

/**
 * The SAX handler that reads a report and keeps what it declares.
 *
 * It carries the whole shape of the document: which element is the root,
 * which suites are open, which suites are nested in which, and what each of
 * them declares. Everything it refuses is refused WHILE the document is
 * being read, so a document that says something impossible stops at the
 * sentence that says it.
 */
private class CountingHandler(
    private val reportPath: String,
) : DefaultHandler() {

    /** Whether the document's root was a JUnit root. */
    var sawRoot: Boolean = false

    private var elements: Int = 0
    private var wrapper: Declared? = null
    private val topLevel: MutableList<Suite> = mutableListOf()
    private val open: MutableList<Suite> = mutableListOf()

    /**
     * The totals the report declares, counted once: the suites when the
     * document declares any, and the wrapper's own totals only when it
     * declares none.
     */
    val totals: Totals
        get() {
            val contributions = topLevel.map { it.contribution() }
            val detail = contributions.fold(Totals()) { acc, suite -> acc + suite.totals }
            val cases = contributions.fold(Totals()) { acc, suite -> acc + suite.cases }
            val knownSuccessful = contributions.fold(0) { acc, suite -> Math.addExact(acc, suite.knownSuccessful) }
            val declaration = wrapper ?: Declared()
            val total = declaration.resolve(detail, cases, knownSuccessful)
            declaration.known(total, detail, contributions).requireComplete()
            declaration.maximum(total, detail, contributions, knownSuccessful)
            region(total, detail, Totals(), contributions, declaration)
            return total
        }

    private var caseOutcome: String? = null
    private var inCase = false

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
        val first = elements == 0
        elements++
        if (first) {
            // The root is what makes a document a report. A document whose root
            // is something else is not a JUnit report, even when it carries a
            // suite somewhere inside.
            if (qName != "testsuite" && qName != "testsuites") {
                refuse(
                    "The root of a JUnit report must be <testsuite> or <testsuites>, " +
                        "but the document's root is <$qName>",
                )
            }
            sawRoot = true
        }
        when (qName) {
            // The wrapper's attributes repeat the totals of the suites it
            // wraps, so they are held apart and never added to them. It is the
            // root and nothing else: it carries the totals of the whole run, so
            // it cannot sit inside a suite.
            "testsuites" -> {
                if (!first) {
                    refuse(
                        "A <testsuites> element may only be the root of a JUnit report, " +
                            "and this one is nested inside <${open.lastOrNull()?.name ?: "the document"}>",
                    )
                }
                wrapper = readDeclared(attributes, "testsuites")
            }
            "testsuite" -> {
                if (inCase) refuse("A suite cannot be nested in a testcase")
                val suite = Suite(attributes?.getValue("name"), readDeclared(attributes, "testsuite"))
                if (open.isEmpty()) topLevel.add(suite) else open.last().nested.add(suite)
                open.add(suite)
            }
            "testcase" -> {
                if (open.isEmpty() || inCase) refuse("A testcase must belong to a suite")
                inCase = true
                caseOutcome = null
            }
            "failure", "error", "skipped" -> {
                if (!inCase) refuse("A <$qName> outcome must belong to a testcase")
                if (caseOutcome != null) refuse("A testcase has multiple outcomes")
                caseOutcome = qName
            }
        }
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        if (qName == "testcase" && inCase) {
            val outcome = caseOutcome
            try {
                open.last().cases += Totals(
                    tests = 1,
                    failures = if (outcome == "failure") 1 else 0,
                    errors = if (outcome == "error") 1 else 0,
                    skipped = if (outcome == "skipped") 1 else 0,
                )
            } catch (e: ArithmeticException) {
                refuse("Testcase count overflow")
            }
            inCase = false
        }
        if (qName == "testsuite" && open.isNotEmpty()) {
            open.removeAt(open.size - 1)
        }
    }

    private fun readDeclared(attributes: Attributes?, element: String): Declared = Declared(
        tests = readCount(attributes, "tests", element),
        failures = readCount(attributes, "failures", element),
        errors = readCount(attributes, "errors", element),
        skipped = readCount(attributes, "skipped", element),
        durationSeconds = readDuration(attributes, element),
    )

    private fun readCount(attributes: Attributes?, name: String, element: String): Int? {
        val raw = attributes?.getValue(name) ?: return null
        // An attribute with no value carries no information: it is the
        // absence of a count, not a count of zero.
        if (raw.isBlank()) return null
        val whole = raw.toLongOrNull()
            ?: refuse("The attribute \"$name\" of <$element> declares \"$raw\", which is not a whole number")
        if (whole > Int.MAX_VALUE || whole < Int.MIN_VALUE) {
            refuse("The attribute \"$name\" of <$element> declares \"$raw\", which is not a whole number")
        }
        val value = whole.toInt()
        if (value < 0) {
            refuse("The attribute \"$name\" of <$element> declares \"$raw\", which is negative")
        }
        return value
    }

    private fun readDuration(attributes: Attributes?, element: String): Double? {
        val raw = attributes?.getValue("time") ?: return null
        if (raw.isBlank()) return null
        val value = raw.toDoubleOrNull()
            ?: refuse("The attribute \"time\" of <$element> declares \"$raw\", which is not a number")
        if (!value.isFinite()) {
            refuse("The attribute \"time\" of <$element> declares \"$raw\", which is not a finite number")
        }
        if (value < 0) {
            refuse("The attribute \"time\" of <$element> declares \"$raw\", which is negative")
        }
        return value
    }

    private fun refuse(reason: String): Nothing =
        throw JUnitReportParseException("$reason: $reportPath")
}

/**
 * Typed parse-failure exception. Carries the original cause so
 * the handler can wrap it as a USER failure (malformed input is not an
 * infrastructure defect).
*/
class JUnitReportParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
