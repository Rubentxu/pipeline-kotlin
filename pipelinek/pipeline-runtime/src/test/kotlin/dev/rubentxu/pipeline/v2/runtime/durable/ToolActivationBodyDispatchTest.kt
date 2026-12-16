package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.ContextOverlay
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.StepDescriptorRegistry
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.step.BodyExecutionSupport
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
import dev.rubentxu.pipeline.v2.events.durable.InMemoryOperationJournal
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialLeaseAdmission
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeFailure
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeOutcome
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopePort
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
 * The `withTools` scope at the body dispatch seam.
 *
 * The claim under trial is the activation's lifecycle: requirements are
 * acquired before any child runs, the child launches under the composed
 * environment while the parent's options stay untouched, the context the
 * child receives records releases and no paths, and every handle is closed
 * when the scope ends — including when the body is cancelled out of.
 */
class ToolActivationBodyDispatchTest {

    private val sink = RecordingEventSink()
    private val provider = CountingProvider()

    private fun dispatch(
        options: ShOptions,
        dispatcher: BodyChildDispatcher,
    ): StepOutcome = runBlocking {
        bodyDispatch().dispatchBody(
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

    private fun bodyDispatch(): BodyDispatch {
        val engine = BodyExecutionEngine(
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
            telemetry = NoopPipelineTelemetry,
        )
        return BodyDispatch(
            bodyPolicyResolver = StepDescriptorRegistry.standard()
                .bodyPolicyResolver(BodyExecutionSupport.SCOPED_SEQUENTIAL_RETRYING_FOLDING),
            bodyExecutionEngine = engine,
            bodyInvokerAdapter = BodyInvokerAdapter(),
            leaseAdmission = CredentialLeaseAdmission(
                CredentialScopePort { _, _ ->
                    CredentialScopeOutcome.Unavailable(CredentialScopeFailure.StoreUnavailable("not used"))
                },
            ),
            journal = InMemoryOperationJournal(FixedClock),
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
            toolProvider = provider,
        )
    }

    private fun block() = BlockStepNode(
        id = StepId("withTools-body-0"),
        pluginStepId = PluginStepId("core.withTools"),
        payload = VersionedStepPayload(
            schemaVersion = "dsl-v1",
            encoded = """{"kind":"withTools","tools":[{"name":"probe","version":"1"}]}""",
        ),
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
    fun `the child runs under the composed environment, the parent keeps its own, and the handle closes`() {
        val options = parentOptions()
        val requests = mutableListOf<StepDispatchRequest>()

        val outcome = dispatch(options, BodyChildDispatcher { request ->
            requests.add(request)
            StepOutcome.Success
        })

        assertEquals(StepOutcome.Success, outcome)
        val request = requests.single()
        val childPath = request.shOptions.env["PATH"]?.materialize().orEmpty()
        assertTrue(
            childPath.startsWith("/opt/tools/probe/1/bin"),
            "the tool directory leads the child PATH: $childPath",
        )
        assertTrue(childPath.endsWith("/usr/bin"), "the parent PATH follows: $childPath")
        assertEquals(
            "/opt/tools/probe/1",
            request.shOptions.env["PROBE_HOME"]?.materialize(),
            "the tool export reaches the child",
        )
        assertEquals(
            "/usr/bin",
            options.env["PATH"]?.materialize(),
            "the parent options are not mutated by the scope",
        )
        assertEquals(
            listOf(ToolRelease("probe", "1", Digest("sha256:probe-1"))),
            (request.spanScope.ambient.overlays.single() as ContextOverlay.Tools).releases,
            "the child context records the release identity, not its path",
        )
        assertEquals(1, provider.closed, "the handle is released when the scope ends")
    }

    @Test
    fun `a cancelled body still releases its handles`() {
        val cancelling = BodyChildDispatcher { _: StepDispatchRequest ->
            throw CancellationException("parent gone")
        }

        assertThrows(CancellationException::class.java) {
            dispatch(parentOptions(), cancelling)
        }

        assertEquals(1, provider.closed, "cancellation out of the body releases the activation")
    }

    @Test
    fun `an absent tool refuses the scope by name before any child runs`() {
        provider.refuse = true
        val dispatched = mutableListOf<StepDispatchRequest>()

        val outcome = dispatch(parentOptions(), BodyChildDispatcher { request ->
            dispatched.add(request)
            StepOutcome.Success
        })

        assertTrue(dispatched.isEmpty(), "no child may run under an activation that was refused")
        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.INFRASTRUCTURE, failure.failure.kind)
        assertTrue(
            failure.failure.message.contains("probe") && failure.failure.message.contains("not installed"),
            "the refusal names the tool: ${failure.failure.message}",
        )
        val published = sink.events.filterIsInstance<StepFailed>().single()
        assertEquals("withTools", published.stepType)
        assertTrue(published.message.contains("probe"))
        assertEquals(0, provider.closed, "nothing was acquired, so nothing is released")
    }

    private class CountingProvider : ToolProvider {
        var closed = 0
        var refuse = false

        override fun acquire(requirement: ToolRequirement): ToolAcquisition {
            if (refuse) {
                return ToolAcquisition.Refused(ToolRefusal.NotInstalled(requirement))
            }
            val materialization = ToolMaterialization(
                release = ToolRelease("probe", "1", Digest("sha256:probe-1")),
                root = "/opt/tools/probe/1",
                binDirectories = listOf("/opt/tools/probe/1/bin"),
                exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
            )
            return ToolAcquisition.Acquired(
                object : ToolHandle {
                    override val materialization: ToolMaterialization = materialization
                    override fun close() {
                        closed++
                    }
                },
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
}
