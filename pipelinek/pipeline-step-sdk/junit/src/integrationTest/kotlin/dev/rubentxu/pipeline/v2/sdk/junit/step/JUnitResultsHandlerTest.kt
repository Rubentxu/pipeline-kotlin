package dev.rubentxu.pipeline.v2.sdk.junit.step

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.step.EXECUTION_LOCATION_CAPABILITY
import dev.rubentxu.pipeline.v2.domain.step.StepCapability
import dev.rubentxu.pipeline.v2.domain.step.StepCapabilityAccess
import dev.rubentxu.pipeline.v2.domain.step.StepHandlerContext
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import java.nio.file.Files
import java.nio.file.Path
import kotlin.reflect.KClass
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class JUnitResultsHandlerTest {
    @TempDir
    lateinit var workspace: Path

    private fun <T> runHandler(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(value: Result<T>) { result = value }
        })
        return checkNotNull(result) { "handler unexpectedly suspended" }.getOrThrow()
    }

    private fun handlerContext(): StepHandlerContext {
        val location = ExecutionLocation(WorkspaceLease.Managed(workspace), workspace)
        val capabilities = object : StepCapabilityAccess {
            override fun available() = setOf(EXECUTION_LOCATION_CAPABILITY)
            override fun <T : Any> get(key: StepCapability, type: KClass<T>): T {
                require(key == EXECUTION_LOCATION_CAPABILITY)
                return type.java.cast(location)
            }
        }
        return StepHandlerContext(RunId("run-1"), 0, capabilities)
    }

    @Test
    fun `the real handler applies failure policy to a report read from the workspace`() {
        Files.writeString(workspace.resolve("report.xml"), "<testsuite><testcase><failure/></testcase></testsuite>")
        val context = handlerContext()
        val handler = JUnitResultsStepDefinition().handler
        val strict = runHandler { handler.execute(JUnitResultsInput("report.xml", ".", true), context) }
        val informational = runHandler { handler.execute(JUnitResultsInput("report.xml", ".", false), context) }
        assertTrue(strict.outcome is StepOutcome.Failure)
        assertTrue(informational.outcome is StepOutcome.Success)
        assertEquals(1, strict.summary.failed)
        assertEquals(strict.summary, informational.summary)
        Files.writeString(workspace.resolve("report.xml"), "<testsuite tests=\"1\"/>")
        val unknown = runHandler { handler.execute(JUnitResultsInput("report.xml", ".", true), context) }
        assertTrue(unknown.outcome is StepOutcome.Failure)
        assertTrue((unknown.outcome as StepOutcome.Failure).failure.message.contains("unknown"))
    }

    @Test
    fun `a report the parser refuses is a failure the failure policy cannot turn into a success`() {
        // A report nested deeper than the parser reads is refused, and the
        // refusal is a report the step never finished reading. The failure
        // policy decides what a REPORTED failure means; it must not turn a
        // report that was never read into a run without failures.
        val deep = buildString {
            repeat(200) { append("<testsuite>") }
            repeat(200) { append("</testsuite>") }
        }
        Files.writeString(workspace.resolve("deep.xml"), deep)
        val handler = JUnitResultsStepDefinition().handler
        val context = handlerContext()
        val strict = runHandler { handler.execute(JUnitResultsInput("deep.xml", ".", true), context) }
        val informational = runHandler { handler.execute(JUnitResultsInput("deep.xml", ".", false), context) }
        assertTrue(strict.outcome is StepOutcome.Failure)
        assertTrue(informational.outcome is StepOutcome.Failure)
        assertTrue((informational.outcome as StepOutcome.Failure).failure.message.contains("nests deeper than"))
    }
}
