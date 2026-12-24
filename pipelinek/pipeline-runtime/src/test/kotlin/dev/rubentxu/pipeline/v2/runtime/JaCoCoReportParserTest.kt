package dev.rubentxu.pipeline.v2.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * The structural reading of a JaCoCo LINE counter: the scope is the producer's word,
 * the counter is that scope's direct child, and attribute order is nobody's business.
 *
 * The fixtures carry, inside ONE document, counters for a method, two classes, two
 * packages and the report — each declaring different numbers — so a reader that takes
 * the first, the last, or any counter it happens to meet is caught naming the wrong
 * scope. Attribute order varies between fixtures (the type first, the type last, the
 * counts swapped) because a tree reader never notices and a text reader must.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class JaCoCoReportParserTest {

    /**
     * One document, six scopes, six different declarations. The report's own LINE is
     * 1 missed / 9 covered; the first package's is 5 / 5; the second's is 0 / 4; the
     * classes and the method inside them declare still other numbers. Whichever scope
     * a verdict names, only that scope's direct-child counter may answer.
     */
    private val multiScopeXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <report name="app">
          <package name="com/example/alpha">
            <class name="com/example/alpha/First" sourcefilename="First.java">
              <method name="run" desc="()V" line="3">
                <counter type="LINE" missed="40" covered="1"/>
              </method>
              <counter type="LINE" missed="30" covered="2"/>
              <counter type="INSTRUCTION" missed="50" covered="7"/>
            </class>
            <class name="com/example/alpha/Second" sourcefilename="Second.java">
              <counter covered="3" type="LINE" missed="20"/>
            </class>
            <counter type="LINE" missed="5" covered="5"/>
          </package>
          <package name="com/example/beta">
            <class name="com/example/beta/Third" sourcefilename="Third.java">
              <counter missed="6" covered="6" type="LINE"/>
            </class>
            <counter type="LINE" missed="0" covered="4"/>
          </package>
          <counter type="INSTRUCTION" missed="9" covered="91"/>
          <counter type="LINE" missed="1" covered="9"/>
        </report>
    """.trimIndent()

    private fun parse(xml: String, scope: JaCoCoScope): JaCoCoLineVerdict =
        JaCoCoReportParser.parseBytes(xml.toByteArray(StandardCharsets.UTF_8), scope)

    private fun present(xml: String, scope: JaCoCoScope): JaCoCoLineVerdict.Present =
        assertInstanceOf(JaCoCoLineVerdict.Present::class.java, parse(xml, scope))

    @Test
    fun `the report scope reads the report's own counter, not the last one met`() {
        val verdict = present(multiScopeXml, JaCoCoScope.Report)
        assertEquals(1L, verdict.missed)
        assertEquals(9L, verdict.covered)
        assertEquals(90L, verdict.percent)
    }

    @Test
    fun `each package scope reads its own direct-child counter`() {
        val alpha = present(multiScopeXml, JaCoCoScope.Package("com/example/alpha"))
        assertEquals(5L, alpha.missed)
        assertEquals(5L, alpha.covered)

        val beta = present(multiScopeXml, JaCoCoScope.Package("com/example/beta"))
        assertEquals(0L, beta.missed)
        assertEquals(4L, beta.covered)
        assertEquals(100L, beta.percent)
    }

    @Test
    fun `a class scope reads the class counter, never the method counter nested inside it`() {
        val first = present(multiScopeXml, JaCoCoScope.Class("com/example/alpha/First"))
        assertEquals(30L, first.missed)
        assertEquals(2L, first.covered)
    }

    @Test
    fun `attribute order does not change the counter that is read`() {
        val swapped = present(multiScopeXml, JaCoCoScope.Class("com/example/alpha/Second"))
        assertEquals(20L, swapped.missed)
        assertEquals(3L, swapped.covered)

        val typeLast = present(multiScopeXml, JaCoCoScope.Class("com/example/beta/Third"))
        assertEquals(6L, typeLast.missed)
        assertEquals(6L, typeLast.covered)
    }

    @Test
    fun `the percent is integer division of the proven proportion`() {
        val twoOfThree = present(
            """<report name="r"><counter type="LINE" missed="1" covered="2"/></report>""",
            JaCoCoScope.Report,
        )
        assertEquals(66L, twoOfThree.percent)
        assertEquals(3L, twoOfThree.total)
    }

    @Test
    fun `an undeclared package scope is absent, not another package's counter`() {
        assertEquals(
            JaCoCoLineVerdict.Absent,
            parse(multiScopeXml, JaCoCoScope.Package("com/example/gamma")),
        )
    }

    @Test
    fun `a scope whose element declares no LINE counter is absent`() {
        val noLine = """
            <report name="r">
              <package name="p">
                <counter type="INSTRUCTION" missed="3" covered="7"/>
                <counter type="BRANCH" missed="1" covered="1"/>
              </package>
              <counter type="INSTRUCTION" missed="3" covered="7"/>
            </report>
        """.trimIndent()
        assertEquals(JaCoCoLineVerdict.Absent, parse(noLine, JaCoCoScope.Package("p")))
        assertEquals(JaCoCoLineVerdict.Absent, parse(noLine, JaCoCoScope.Report))
    }

    @Test
    fun `a counter over no lines is zero, and zero is not absent`() {
        val zero = """<report name="r"><counter type="LINE" missed="0" covered="0"/></report>"""
        assertEquals(JaCoCoLineVerdict.Zero, parse(zero, JaCoCoScope.Report))
    }

    @Test
    fun `a negative count is invalid, not a number to judge`() {
        val negative = """<report name="r"><counter type="LINE" missed="-1" covered="2"/></report>"""
        val verdict = assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(negative, JaCoCoScope.Report))
        assertTrue(verdict.reason.contains("missed"), verdict.reason)
    }

    @Test
    fun `a non-numeric count is invalid`() {
        val words = """<report name="r"><counter type="LINE" missed="many" covered="2"/></report>"""
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(words, JaCoCoScope.Report))
    }

    @Test
    fun `a counter missing one of its counts is invalid`() {
        val half = """<report name="r"><counter type="LINE" covered="2"/></report>"""
        val verdict = assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(half, JaCoCoScope.Report))
        assertTrue(verdict.reason.contains("missed"), verdict.reason)
    }

    @Test
    fun `malformed XML is invalid, never absent`() {
        val truncated = """<report name="r"><counter type="LINE" missed="1" covered="2"/>"""
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(truncated, JaCoCoScope.Report))
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse("", JaCoCoScope.Report))
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse("not xml at all", JaCoCoScope.Report))
    }

    @Test
    fun `a root that is not a report is invalid`() {
        val other = """<testsuite name="x"><counter type="LINE" missed="1" covered="2"/></testsuite>"""
        val verdict = assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(other, JaCoCoScope.Report))
        assertTrue(verdict.reason.contains("testsuite"), verdict.reason)
    }

    @Test
    fun `a scope declaring its LINE counter twice has no verdict`() {
        val twice = """
            <report name="r">
              <counter type="LINE" missed="1" covered="2"/>
              <counter type="LINE" missed="3" covered="4"/>
            </report>
        """.trimIndent()
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(twice, JaCoCoScope.Report))
    }

    @Test
    fun `the DOCTYPE every real JaCoCo report carries is judged, and its DTD is never fetched`() {
        // The literal PUBLIC declaration a JaCoCo producer writes on every report.
        // No report.dtd exists beside this fixture, so reaching Present proves the
        // declaration was read as a declaration and nothing was resolved from it.
        val jacoco = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">
            <report name="app">
              <package name="com/example">
                <counter type="LINE" missed="40" covered="60"/>
              </package>
              <counter type="LINE" missed="20" covered="313"/>
            </report>
        """.trimIndent()
        val verdict = present(jacoco, JaCoCoScope.Report)
        assertEquals(20L, verdict.missed)
        assertEquals(313L, verdict.covered)
        assertEquals(93L, verdict.percent)
    }

    @Test
    fun `a DOCTYPE declaring an external entity is refused, not resolved`() {
        val xxe = """
            <?xml version="1.0"?>
            <!DOCTYPE report [ <!ENTITY xxe SYSTEM "file:///etc/hostname"> ]>
            <report name="r"><counter type="LINE" missed="&xxe;" covered="2"/></report>
        """.trimIndent()
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(xxe, JaCoCoScope.Report))
    }

    @Test
    fun `a DOCTYPE declaring an expandible entity is refused, not expanded`() {
        // An internal entity needs no network to be dangerous: in an attribute it
        // expands into the count itself, so the document would judge a number it
        // wrote by reference instead of by value.
        val entity = """
            <?xml version="1.0"?>
            <!DOCTYPE report [ <!ENTITY missed "5"> ]>
            <report name="r"><counter type="LINE" missed="&missed;" covered="2"/></report>
        """.trimIndent()
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(entity, JaCoCoScope.Report))
    }

    @Test
    fun `a DOCTYPE declaring an attribute default is refused, not applied`() {
        // A default would supply the very count the counter omits: the verdict
        // would be the DTD's declaration, not the report's.
        val attlist = """
            <?xml version="1.0"?>
            <!DOCTYPE report [ <!ATTLIST counter missed CDATA "999"> ]>
            <report name="r"><counter type="LINE" covered="2"/></report>
        """.trimIndent()
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, parse(attlist, JaCoCoScope.Report))
    }

    @Test
    fun `a stream over the byte budget is invalid before it is parsed`() {
        val verdict = JaCoCoReportParser.parse(
            xml = ByteArrayInputStream(multiScopeXml.toByteArray(StandardCharsets.UTF_8)),
            scope = JaCoCoScope.Report,
            limits = JaCoCoParseLimits(maxBytes = 16L),
        )
        assertInstanceOf(JaCoCoLineVerdict.Invalid::class.java, verdict)
    }

    @Test
    fun `the scope wire pair refuses the shapes that cannot scope`() {
        assertTrue(
            runCatching { JaCoCoScope.fromWire("package", null) }.exceptionOrNull() is IllegalArgumentException,
        )
        assertTrue(
            runCatching { JaCoCoScope.fromWire("report", "com/example") }.exceptionOrNull() is IllegalArgumentException,
        )
        assertTrue(
            runCatching { JaCoCoScope.fromWire("module", "x") }.exceptionOrNull() is IllegalArgumentException,
        )
        assertEquals(JaCoCoScope.Report, JaCoCoScope.fromWire("report", null))
        assertEquals(JaCoCoScope.Package("p"), JaCoCoScope.fromWire("package", "p"))
        assertEquals(JaCoCoScope.Class("c"), JaCoCoScope.fromWire("class", "c"))
    }
}
