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

    @Test
    fun `the real handler applies failure policy to a report read from the workspace`() {
        Files.writeString(workspace.resolve("report.xml"), "<testsuite><testcase><failure/></testcase></testsuite>")
        val location = ExecutionLocation(WorkspaceLease.Managed(workspace), workspace)
        val capabilities = object : StepCapabilityAccess {
            override fun available() = setOf(EXECUTION_LOCATION_CAPABILITY)
            override fun <T : Any> get(key: StepCapability, type: KClass<T>): T {
                require(key == EXECUTION_LOCATION_CAPABILITY)
                return type.java.cast(location)
            }
        }
        val context = StepHandlerContext(RunId("run-1"), 0, capabilities)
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
}
