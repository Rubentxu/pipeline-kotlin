package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentProvider
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import dev.rubentxu.pipeline.v2.domain.environment.checkAgainst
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
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.AcquiredCredentialScope
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialLeaseAdmission
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeCleanup
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeFailure
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeOutcome
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopePort
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import java.nio.file.Path
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf

/**
 * The environment activation at its own seam.
 *
 * The claim under trial is the activation lifecycle under one owner:
 * the pinned identity is journaled, tools are acquired and composed over
 * the parent, only then are credentials leased, and the child runs under
 * the composed environment while every resource stays open. Release runs
 * in the inverse order of acquisition — the lease first, then the tool
 * handles reversed — on the normal sequence and on every interleaved
 * failure: a refused tool, a refused lease after the tools were acquired,
 * a body failure with a failing cleanup, and cancellation.
 */
class EnvironmentBodyTest {

    private val sink = RecordingEventSink()
    private val released = mutableListOf<String>()
    private val journal = InMemoryOperationJournal(FixedClock)
    private val toolProvider = RecordingToolProvider(released)
    private val scope = FakeScope(released)
    private var refusedLease = false

    private val definition = ReusableEnvironment(
        name = ENVIRONMENT_NAME,
        revision = "1",
        tools = listOf(ToolRequirement("probe", "1"), ToolRequirement("probe2", "2")),
        variables = EnvironmentSpec(mapOf("TARGET" to "staging")),
        credentials = listOf(StringBindingSpec(CredentialsId("deploy-key"), "DEPLOY_KEY")),
    )

    private fun environmentBody(): EnvironmentBody {
        val engine = BodyExecutionEngine(
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
            telemetry = NoopPipelineTelemetry,
        )
        val port = CredentialScopePort { _, _ ->
            if (refusedLease) {
                CredentialScopeOutcome.Unavailable(CredentialScopeFailure.StoreUnavailable("store down"))
            } else {
                CredentialScopeOutcome.Acquired(scope)
            }
        }
        val leaseAdmission = CredentialLeaseAdmission(port)
        val credentialBody = CredentialBody(
            leaseAdmission = leaseAdmission,
            bodyExecutionEngine = engine,
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
        )
        return EnvironmentBody(
            environmentPin = EnvironmentPin(DurableInvocationRecord(journal)),
            environmentProvider = FixedEnvironmentProvider(definition),
            toolProvider = toolProvider,
            leaseAdmission = leaseAdmission,
            credentialBody = credentialBody,
            bodyExecutionEngine = engine,
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
        )
    }

    private fun execute(
        options: ShOptions,
        dispatcher: BodyChildDispatcher,
    ): StepOutcome = runBlocking {
        environmentBody().execute(
            reference = definition.pinnedReference(),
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
        id = StepId("withEnvironment-body-0"),
        pluginStepId = PluginStepId("core.withEnvironment"),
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
    fun `the child runs under the composed environment and release is the inverse of acquisition`() {
        val options = parentOptions()
        val requests = mutableListOf<StepDispatchRequest>()
        var releasedDuringBody: List<String>? = null

        val outcome = execute(
            options = options,
            dispatcher = BodyChildDispatcher { request ->
                requests.add(request)
                releasedDuringBody = released.toList()
                StepOutcome.Success
            },
        )

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(
            emptyList<String>(),
            releasedDuringBody,
            "nothing is released while the body runs",
        )
        assertEquals(
            listOf("lease", "probe2", "probe"),
            released,
            "the lease acquired last releases first, then the tools in reverse",
        )
        assertEquals(1, scope.closes)
        val request = requests.single()
        val childPath = request.shOptions.env["PATH"]?.materialize().orEmpty()
        assertTrue(childPath.startsWith("/opt/tools/probe/1/bin"), "the first tool leads: $childPath")
        assertTrue(childPath.contains("/opt/tools/probe2/2/bin"), "the second tool follows: $childPath")
        assertTrue(childPath.endsWith("/usr/bin"), "the parent PATH follows: $childPath")
        assertEquals("staging", request.shOptions.env["TARGET"]?.materialize())
        assertEquals("/opt/tools/probe/1", request.shOptions.env["PROBE_HOME"]?.materialize())
        assertEquals(
            SECRET,
            request.shOptions.env["DEPLOY_KEY"]?.materialize(),
            "the leased credential reaches the child under its declared variable",
        )
        assertEquals("/usr/bin", options.env["PATH"]?.materialize(), "the parent options are not mutated")
        assertEquals(null, options.env["TARGET"], "the parent options gain no activation variable")
        assertNotNull(
            journal.get(PIN_OPERATION_ID, DurableInvocationRecord.ATTEMPT),
            "the first entry journals the pinned identity before acquiring anything",
        )
        assertNoSecretPrinted()
    }

    @Test
    fun `a refused tool runs no body releases what was already acquired and never leases`() {
        toolProvider.refusedNames = setOf("probe2")
        val dispatched = mutableListOf<StepDispatchRequest>()

        val outcome = execute(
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
            failure.failure.message.contains("withEnvironment") &&
                failure.failure.message.contains("probe2") &&
                failure.failure.message.contains("not installed"),
            "the refusal names the tool: ${failure.failure.message}",
        )
        val published = sink.events.filterIsInstance<StepFailed>().single()
        assertEquals("withEnvironment", published.stepType)
        assertTrue(published.message.contains("probe2"))
        assertEquals(listOf("probe"), released, "the handle acquired before the refusal releases once")
        assertEquals(0, scope.closes, "a tool refusal never opens the credential store")
        assertNoSecretPrinted(failure.failure.message)
    }

    @Test
    fun `a refused lease after the tools were acquired releases the tools in reverse order`() {
        refusedLease = true
        val dispatched = mutableListOf<StepDispatchRequest>()

        val outcome = execute(
            options = parentOptions(),
            dispatcher = BodyChildDispatcher { request ->
                dispatched.add(request)
                StepOutcome.Success
            },
        )

        assertTrue(dispatched.isEmpty(), "no child may run under an activation that was refused")
        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.INFRASTRUCTURE, failure.failure.kind)
        assertEquals("store down", failure.failure.message)
        val published = sink.events.filterIsInstance<StepFailed>().single()
        assertEquals("withEnvironment", published.stepType)
        assertEquals("store down", published.message)
        assertEquals(
            listOf("probe2", "probe"),
            released,
            "the tools acquired before the lease refusal release in reverse order",
        )
        assertEquals(0, scope.closes, "nothing was leased, so nothing is released")
        assertNoSecretPrinted(failure.failure.message)
    }

    @Test
    fun `a body failure stays primary when the cleanup also fails and release stays in reverse order`() {
        scope.cleanup = CredentialScopeCleanup.Failed(
            orphanPaths = listOf(Path.of("/nonexistent/orphan")),
            message = "wipe failed",
        )

        val outcome = execute(
            options = parentOptions(),
            dispatcher = BodyChildDispatcher {
                StepOutcome.Failure(PipelineFailure(FailureKind.USER, "child boom"))
            },
        )

        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.USER, failure.failure.kind, "the body's kind survives")
        assertEquals("child boom", failure.failure.message, "the body's message survives")
        assertInstanceOf<CredentialCleanupFailure>(
            failure.failure.cause,
            "the cleanup failure rides as the cause, not as the verdict",
        )
        assertEquals(listOf("lease", "probe2", "probe"), released)
        assertEquals(1, scope.closes, "the lease is released exactly once even on double failure")
        assertNoSecretPrinted(failure.failure.message)
    }

    @Test
    fun `a cancelled body still releases the lease and the tools in reverse order`() {
        assertThrows(CancellationException::class.java) {
            execute(
                options = parentOptions(),
                dispatcher = BodyChildDispatcher { throw CancellationException("parent gone") },
            )
        }

        assertEquals(listOf("lease", "probe2", "probe"), released)
        assertEquals(1, scope.closes, "cancellation out of the body releases the lease once")
        assertNoSecretPrinted()
    }

    private fun assertNoSecretPrinted(vararg extraTexts: String) {
        assertTrue(
            sink.events.none { it.toString().contains(SECRET) },
            "no event may carry the secret value",
        )
        assertTrue(
            journal.listForRun("run-1").none { it.toString().contains(SECRET) },
            "no journal row may carry the secret value",
        )
        extraTexts.forEach { text ->
            assertFalse(text.contains(SECRET), "no outcome text may carry the secret value")
        }
    }

    private class FixedEnvironmentProvider(
        private val definition: ReusableEnvironment,
    ) : EnvironmentProvider {
        override fun resolve(reference: EnvironmentReference): EnvironmentResolution {
            val refusal = reference.checkAgainst(definition)
            return if (refusal == null) {
                EnvironmentResolution.Resolved(definition)
            } else {
                EnvironmentResolution.Refused(refusal)
            }
        }
    }

    private class RecordingToolProvider(
        private val released: MutableList<String>,
    ) : ToolProvider {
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
                        released.add(materialization.release.name)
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

    private class FakeScope(
        private val released: MutableList<String>,
    ) : AcquiredCredentialScope {
        var closes = 0
        var cleanup: CredentialScopeCleanup = CredentialScopeCleanup.Cleaned

        override val env: Map<String, SecretHandle> = mapOf("DEPLOY_KEY" to SecretHandle.plain(SECRET))
        override val credentials: List<CredentialsId> = listOf(CredentialsId("deploy-key"))

        override fun close(): CredentialScopeCleanup {
            closes++
            released.add("lease")
            return cleanup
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
        const val SECRET = "test-only-secret-value"
        const val ENVIRONMENT_NAME = "java-deploy"
        const val PIN_OPERATION_ID = "run-1-s0-0-environment-pin"
    }
}

