package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.ContextOverlay
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolHandle
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StepFailed
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import java.nio.file.Path
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf

/**
 * The tool activation at its own seam.
 *
 * The claim under trial is the activation lifecycle: requirements are
 * acquired before any child runs, a refused tool runs no body at all, the
 * child runs under the composed environment while every handle stays open,
 * and the handles are released in reverse acquisition order exactly once
 * on every path out of the body — success, a body failure, and cancellation.
 */
class ToolBodyTest {

    private val sink = RecordingEventSink()
    private val provider = RecordingProvider()

    private fun toolBody(): ToolBody {
        val engine = BodyExecutionEngine(
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
            telemetry = NoopPipelineTelemetry,
        )
        return ToolBody(
            toolProvider = provider,
            bodyExecutionEngine = engine,
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
        )
    }

    private fun execute(
        requirements: List<ToolRequirement>,
        options: ShOptions,
        dispatcher: BodyChildDispatcher,
    ): StepOutcome = runBlocking {
        toolBody().execute(
            requirements = requirements,
            block = block(),
            runId = RunId("run-1"),
            stageName = "build",
            stageIndex = 0,
            stepIndex = 0,
            stageShOptions = options,
            parentBodyPath = emptyList(),
            spanScope = SpanScope.EMPTY,
            reentry = dispatcher,
        )
    }

    private fun block() = BlockStepNode(
        id = StepId("withTools-body-0"),
        pluginStepId = PluginStepId("core.withTools"),
        payload = VersionedStepPayload(schemaVersion = "dsl-v1", encoded = "{}"),
        body = listOf(
            OpaqueStepNode(
                id = StepId("child-0"),
                pluginStepId = PluginStepId("core.sh"),
                payload = VersionedStepPayload(schemaVersion = "dsl-v1", encoded = "{}"),
            ),
        ),
    )

    private fun parentOptions() = ShOptions(
        workspaceRoot = Path.of("/nonexistent/pipelinek-workspace"),
        captureStdout = false,
        timeoutMs = null,
        env = mapOf("PATH" to SecretHandle.plain("/usr/bin")),
    )

    @Test
    fun `the child runs under the composed environment and handles release in reverse order`() {
        val options = parentOptions()
        val requests = mutableListOf<StepDispatchRequest>()
        var closedDuringBody: List<String> = listOf("unset")

        val outcome = execute(
            requirements = listOf(PROBE, PROBE_TWO),
            options = options,
            dispatcher = BodyChildDispatcher { request ->
                requests.add(request)
                closedDuringBody = provider.closed.toList()
                StepOutcome.Success
            },
        )

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(emptyList<String>(), closedDuringBody, "every handle stays open while the body runs")
        assertEquals(
            listOf("probe2", "probe"),
            provider.closed,
            "handles acquired in order release in the inverse order",
        )
        val request = requests.single()
        val childPath = request.shOptions.env["PATH"]?.materialize().orEmpty()
        assertTrue(childPath.startsWith("/opt/tools/probe/1/bin"), "the first tool leads: $childPath")
        assertTrue(childPath.contains("/opt/tools/probe2/2/bin"), "the second tool follows: $childPath")
        assertTrue(childPath.endsWith("/usr/bin"), "the parent PATH follows: $childPath")
        assertEquals("/opt/tools/probe/1", request.shOptions.env["PROBE_HOME"]?.materialize())
        assertEquals("/opt/tools/probe2/2", request.shOptions.env["PROBE2_HOME"]?.materialize())
        assertEquals("/usr/bin", options.env["PATH"]?.materialize(), "the parent options are not mutated")
        assertEquals(
            listOf(
                ToolRelease("probe", "1", Digest("sha256:probe-1")),
                ToolRelease("probe2", "2", Digest("sha256:probe2-2")),
            ),
            (request.spanScope.ambient.overlays.single() as ContextOverlay.Tools).releases,
            "the child context records release identities, not paths",
        )
    }

    @Test
    fun `a refused tool runs no body and releases what was already acquired`() {
        provider.refusedNames = setOf("probe2")
        val dispatched = mutableListOf<StepDispatchRequest>()

        val outcome = execute(
            requirements = listOf(PROBE, PROBE_TWO),
            options = parentOptions(),
            dispatcher = BodyChildDispatcher { request ->
                dispatched.add(request)
                StepOutcome.Success
            },
        )

        assertTrue(dispatched.isEmpty(), "no child may run under an activation that was refused")
        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.INFRASTRUCTURE, failure.failure.kind)
        assertTrue(
            failure.failure.message.contains("withTools") &&
                failure.failure.message.contains("probe2") &&
                failure.failure.message.contains("not installed"),
            "the refusal names the tool: ${failure.failure.message}",
        )
        val published = sink.events.filterIsInstance<StepFailed>().single()
        assertEquals("withTools", published.stepType)
        assertTrue(published.message.contains("probe2"))
        assertEquals(listOf("probe"), provider.closed, "the handle acquired before the refusal releases once")
    }

    @Test
    fun `a body failure stays the outcome and handles still release in reverse order`() {
        val outcome = execute(
            requirements = listOf(PROBE, PROBE_TWO),
            options = parentOptions(),
            dispatcher = BodyChildDispatcher {
                StepOutcome.Failure(PipelineFailure(FailureKind.USER, "child boom"))
            },
        )

        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.USER, failure.failure.kind)
        assertEquals("child boom", failure.failure.message)
        assertEquals(listOf("probe2", "probe"), provider.closed)
    }

    @Test
    fun `a cancelled body still releases every handle exactly once in reverse order`() {
        assertThrows(CancellationException::class.java) {
            execute(
                requirements = listOf(PROBE, PROBE_TWO),
                options = parentOptions(),
                dispatcher = BodyChildDispatcher { throw CancellationException("parent gone") },
            )
        }

        assertEquals(listOf("probe2", "probe"), provider.closed)
    }

    private class RecordingProvider : ToolProvider {
        val closed = mutableListOf<String>()
        var refusedNames: Set<String> = emptySet()

        override fun acquire(requirement: ToolRequirement): ToolAcquisition {
            if (requirement.name in refusedNames) {
                return ToolAcquisition.Refused(ToolRefusal.NotInstalled(requirement))
            }
            val materialization = MATERIALIZATIONS.getValue(requirement.name)
            return ToolAcquisition.Acquired(
                object : ToolHandle {
                    override val materialization: ToolMaterialization = materialization
                    override fun close() {
                        closed.add(materialization.release.name)
                    }
                },
            )
        }

        private companion object {
            val MATERIALIZATIONS = mapOf(
                "probe" to ToolMaterialization(
                    release = ToolRelease("probe", "1", Digest("sha256:probe-1")),
                    root = "/opt/tools/probe/1",
                    binDirectories = listOf("/opt/tools/probe/1/bin"),
                    exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
                ),
                "probe2" to ToolMaterialization(
                    release = ToolRelease("probe2", "2", Digest("sha256:probe2-2")),
                    root = "/opt/tools/probe2/2",
                    binDirectories = listOf("/opt/tools/probe2/2/bin"),
                    exports = mapOf("PROBE2_HOME" to "/opt/tools/probe2/2"),
                ),
            )
        }
    }

    private class RecordingEventSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(1_700_000_000_000L)
    }

    private companion object {
        val PROBE = ToolRequirement("probe", "1")
        val PROBE_TWO = ToolRequirement("probe2", "2")
    }
}
