package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue
import dev.rubentxu.pipeline.v2.domain.step.EXECUTION_LOCATION_CAPABILITY
import dev.rubentxu.pipeline.v2.domain.step.StepCapability
import dev.rubentxu.pipeline.v2.domain.step.StepCapabilityAccess
import dev.rubentxu.pipeline.v2.domain.step.StepHandlerContext
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.dsl.CoverageVerificationPayload
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

/**
 * The verdict law of `core.coverage.verify`, measured where the law lives: against a
 * workspace holding real JaCoCo-shaped documents, through the step's own handler.
 *
 * The fixtures put the report counter and a package counter at different proportions in
 * ONE document, so a verdict taken from the wrong scope — or from whichever counter a
 * text scan meets last — is caught: the threshold is judged on the declared scope or
 * the test goes red. Absent, invalid and zero are each measured as the failure they
 * are, and again as the ABSENT status an optional declaration earns, because the two
 * answers must never be confused for one another.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class CoreVerifyCoverageStepTest {

    @TempDir
    lateinit var tempDir: Path

    private val workspace: Path get() = tempDir.resolve("ws")

    /**
     * The report declares 9 of 10 lines covered; its package declares 1 of 4. A verdict
     * on the report passes a 50% floor, a verdict on the package fails it — the scope
     * is the only difference between the two rows below.
     */
    private val scopedXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <report name="app">
          <package name="com/example/alpha">
            <counter type="LINE" missed="3" covered="1"/>
          </package>
          <counter type="LINE" missed="1" covered="9"/>
        </report>
    """.trimIndent()

    private class Seams(private val site: ExecutionLocation) : StepCapabilityAccess {
        override fun available(): Set<StepCapability> = setOf(EXECUTION_LOCATION_CAPABILITY)

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(key: StepCapability, type: KClass<T>): T = when (key) {
            EXECUTION_LOCATION_CAPABILITY -> site as T
            else -> throw AssertionError("the step asked for a capability it does not declare: $key")
        }
    }

    private fun execute(input: VerifyCoverageInput): Any = runBlocking {
        Files.createDirectories(workspace)
        CoreVerifyCoverageStep.definition.handler.execute(
            input,
            StepHandlerContext(
                runId = RunId("run-1"),
                stepIndex = 0,
                capabilities = Seams(
                    ExecutionLocation(
                        workspace = WorkspaceLease.Managed(workspace),
                        cwd = workspace,
                    ),
                ),
            ),
        )
    }

    private fun writeReport(relative: String, xml: String) {
        val target = workspace.resolve(relative)
        Files.createDirectories(target.parent)
        Files.writeString(target, xml)
    }

    private fun failure(output: Any): VerifyCoverageFailureOutput =
        assertInstanceOf(VerifyCoverageFailureOutput::class.java, output)

    @Test
    fun `a counter at the declared floor verifies with its counts`() {
        writeReport("target/site/jacoco/jacoco.xml", scopedXml)
        val output = execute(
            VerifyCoverageInput(report = "target/site/jacoco/jacoco.xml", minPercent = 90),
        )
        val verified = assertInstanceOf(CoverageVerifiedOutput::class.java, output)
        assertEquals(1L, verified.missed)
        assertEquals(9L, verified.covered)
        assertEquals(90L, verified.percent)
        assertEquals(90, verified.minPercent)
        assertEquals(StepOutcome.Success, verified.outcome)
    }

    @Test
    fun `a counter under the declared floor fails naming both numbers`() {
        writeReport("jacoco.xml", scopedXml)
        val output = failure(
            execute(VerifyCoverageInput(report = "jacoco.xml", minPercent = 91)),
        )
        assertEquals(FailureKind.USER, output.failureKind)
        assertTrue(
            output.message.contains("coverage=90") && output.message.contains("threshold=91"),
            output.message,
        )
        assertTrue(output.outcome is StepOutcome.Failure, output.toString())
    }

    @Test
    fun `the declared package scope is judged, not the report that contains it`() {
        writeReport("jacoco.xml", scopedXml)
        val judged = failure(
            execute(
                VerifyCoverageInput(
                    report = "jacoco.xml",
                    scopeKind = "package",
                    scopeName = "com/example/alpha",
                    minPercent = 50,
                ),
            ),
        )
        assertEquals(FailureKind.USER, judged.failureKind)
        assertTrue(judged.message.contains("coverage=25"), judged.message)
    }

    @Test
    fun `an absent report fails a required verification and answers absent to an optional one`() {
        val required = failure(
            execute(VerifyCoverageInput(report = "missing/jacoco.xml", minPercent = 50)),
        )
        assertEquals(FailureKind.SCRIPT, required.failureKind)

        val optional = execute(
            VerifyCoverageInput(report = "missing/jacoco.xml", minPercent = 50, required = false),
        )
        val absent = assertInstanceOf(CoverageAbsentOutput::class.java, optional)
        assertEquals("missing/jacoco.xml", absent.report)
        assertEquals(StepOutcome.Success, absent.outcome)
    }

    @Test
    fun `an absent scope in a present report is absent, under the same law`() {
        writeReport("jacoco.xml", scopedXml)
        val required = failure(
            execute(
                VerifyCoverageInput(
                    report = "jacoco.xml",
                    scopeKind = "package",
                    scopeName = "com/example/gamma",
                    minPercent = 50,
                ),
            ),
        )
        assertEquals(FailureKind.SCRIPT, required.failureKind)

        val optional = execute(
            VerifyCoverageInput(
                report = "jacoco.xml",
                scopeKind = "package",
                scopeName = "com/example/gamma",
                minPercent = 50,
                required = false,
            ),
        )
        assertInstanceOf(CoverageAbsentOutput::class.java, optional)
    }

    @Test
    fun `a counter over no lines fails even when the floor is zero`() {
        writeReport(
            "jacoco.xml",
            """<report name="r"><counter type="LINE" missed="0" covered="0"/></report>""",
        )
        val output = failure(execute(VerifyCoverageInput(report = "jacoco.xml", minPercent = 0)))
        assertEquals(FailureKind.USER, output.failureKind)
        assertTrue(output.message.contains("no line"), output.message)
    }

    @Test
    fun `bytes no parser can judge fail as invalid content, optional or not`() {
        writeReport("jacoco.xml", "<report name=\"r\"><counter type=\"LINE\" missed=\"many\" covered=\"2\"/></report>")
        val required = failure(execute(VerifyCoverageInput(report = "jacoco.xml", minPercent = 50)))
        assertEquals(FailureKind.USER, required.failureKind)
        assertTrue(required.message.contains("invalid"), required.message)

        val optional = failure(
            execute(VerifyCoverageInput(report = "jacoco.xml", minPercent = 50, required = false)),
        )
        assertEquals(FailureKind.USER, optional.failureKind)
    }

    @Test
    fun `an absolute declared path is refused before any read`() {
        val output = failure(
            execute(VerifyCoverageInput(report = "/etc/jacoco.xml", minPercent = 50)),
        )
        assertEquals(FailureKind.SCRIPT, output.failureKind)
    }

    @Test
    fun `a declared path climbing out of the workspace is refused`() {
        val output = failure(
            execute(VerifyCoverageInput(report = "../jacoco.xml", minPercent = 50)),
        )
        assertEquals(FailureKind.SCRIPT, output.failureKind)
    }

    @Test
    fun `the input law refuses a floor outside the percent range and a nameless package scope`() {
        val floor = assertThrows(IllegalArgumentException::class.java) {
            VerifyCoverageInput(report = "jacoco.xml", minPercent = 101)
        }
        assertTrue(floor.message!!.contains("minPercent"), floor.message)

        val negative = assertThrows(IllegalArgumentException::class.java) {
            VerifyCoverageInput(report = "jacoco.xml", minPercent = -1)
        }
        assertTrue(negative.message!!.contains("minPercent"), negative.message)

        val nameless = assertThrows(IllegalArgumentException::class.java) {
            VerifyCoverageInput(report = "jacoco.xml", scopeKind = "package", minPercent = 50)
        }
        assertTrue(nameless.message!!.contains("package"), nameless.message)
    }

    @Test
    fun `the facade payload and the step codec are one canonical format`() {
        val fromFacade = CoverageVerificationPayload.encode(
            report = "target/site/jacoco/jacoco.xml",
            scopeKind = "package",
            scopeName = "com/example/alpha",
            minPercent = 80,
            required = false,
        )
        val input = VerifyCoverageInput(
            report = "target/site/jacoco/jacoco.xml",
            scopeKind = "package",
            scopeName = "com/example/alpha",
            minPercent = 80,
            required = false,
        )
        assertEquals(CoreVerifyCoverageWireCodec.canonicalPayload(input), fromFacade.value)
        assertEquals(input, CoreVerifyCoverageWireCodec.decode(fromFacade))
    }

    @Test
    fun `the default facade payload carries the report scope whole`() {
        val encoded = CoverageVerificationPayload.encode(report = "jacoco.xml", minPercent = 75)
        assertEquals(
            "{\"kind\":\"coverageVerify\",\"report\":\"jacoco.xml\",\"scopeKind\":\"report\"," +
                "\"scopeName\":null,\"minPercent\":75,\"required\":true,\"maxReportBytes\":10485760}",
            encoded.value,
        )
        assertEquals(
            VerifyCoverageInput(report = "jacoco.xml", minPercent = 75),
            CoreVerifyCoverageWireCodec.decode(encoded),
        )
    }

    @Test
    fun `every output kind round-trips through the output codec`() {
        val codec = CoreVerifyCoverageStep.definition.contract.outputCodec
        val cases = listOf(
            CoverageVerifiedOutput(
                report = "jacoco.xml",
                scopeKind = "package",
                scopeName = "com/example/alpha",
                missed = 1L,
                covered = 9L,
                percent = 90L,
                minPercent = 80,
            ),
            CoverageAbsentOutput(report = "jacoco.xml", scopeKind = "report", scopeName = null),
            VerifyCoverageFailureOutput(
                failureKind = FailureKind.USER,
                message = "coverage=10 threshold=80",
            ),
        )
        cases.forEach { output ->
            val encoded = codec.encode(output)
            assertEquals(output, codec.decode(encoded), "round-trip of ${encoded.value}")
        }
        assertTrue(codec.encode(cases[0]).value.contains("\"status\":\"VERIFIED\""))
        assertTrue(codec.encode(cases[1]).value.contains("\"status\":\"ABSENT\""))
        assertTrue(codec.encode(cases[2]).value.contains("\"status\":\"FAILED\""))
    }

    @Test
    fun `the step is registered in the canonical registry under its one key`() {
        val keys = CoreStepRegistryFactory.canonicalStepIds()
        assertTrue(keys.contains("core.coverage.verify"), "registered: ${keys.sorted()}")
        assertEquals(
            CoreVerifyCoverageStep.KEY,
            CoreStepRegistryFactory.registry().definition(CoreVerifyCoverageStep.KEY)?.contract?.key,
        )
    }

    @Test
    fun `a report over the declared byte cap is refused as invalid`() {
        writeReport("jacoco.xml", scopedXml)
        val output = failure(
            execute(
                VerifyCoverageInput(
                    report = "jacoco.xml",
                    minPercent = 50,
                    maxReportBytes = 16L,
                ),
            ),
        )
        assertEquals(FailureKind.USER, output.failureKind)
        assertTrue(output.message.contains("budget"), output.message)
    }

    @Test
    fun `the wire codec refuses a payload of another kind`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            CoreVerifyCoverageWireCodec.decode(EncodedStepValue("{\"kind\":\"other\"}"))
        }
        assertTrue(error.message!!.contains("coverageVerify"), error.message)
    }
}
