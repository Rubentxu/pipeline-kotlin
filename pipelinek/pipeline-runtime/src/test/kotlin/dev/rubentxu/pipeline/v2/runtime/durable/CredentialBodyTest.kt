package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.CredentialsId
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
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StepFailed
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf

/**
 * The credential lease at its own seam.
 *
 * The claim under trial is the lease lifecycle: admission before any child, the child
 * running under the leased overlay, and the release running exactly once on every path
 * out of the body — success, a body failure interleaved with a cleanup failure, and
 * cancellation — while no secret value ever reaches an event or an outcome.
 */
class CredentialBodyTest {

    private val sink = RecordingEventSink()
    private val scope = FakeScope()
    private var refused = false

    private fun credentialBody(): CredentialBody {
        val engine = BodyExecutionEngine(
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
            telemetry = NoopPipelineTelemetry,
        )
        val port = CredentialScopePort { _, _ ->
            if (refused) {
                CredentialScopeOutcome.Unavailable(CredentialScopeFailure.StoreUnavailable("store down"))
            } else {
                CredentialScopeOutcome.Acquired(scope)
            }
        }
        return CredentialBody(
            leaseAdmission = CredentialLeaseAdmission(port),
            bodyExecutionEngine = engine,
            eventSink = sink,
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
        )
    }

    private fun execute(dispatcher: BodyChildDispatcher): StepOutcome = runBlocking {
        credentialBody().execute(
            bindings = listOf(StringBindingSpec(CredentialsId("my-cred"), "MY_SECRET")),
            block = block(),
            runId = RunId("run-1"),
            stageName = "build",
            stageIndex = 0,
            stepIndex = 0,
            stageShOptions = parentOptions(),
            parentBodyPath = emptyList(),
            spanScope = SpanScope.EMPTY,
            reentry = dispatcher,
        )
    }

    private fun block() = BlockStepNode(
        id = StepId("withCredentials-body-0"),
        pluginStepId = PluginStepId("core.withCredentials"),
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
    fun `the child runs under the leased overlay and the lease releases once at the end`() {
        var closesDuringBody = -1
        val requests = mutableListOf<StepDispatchRequest>()

        val outcome = execute(BodyChildDispatcher { request ->
            requests.add(request)
            closesDuringBody = scope.closes
            StepOutcome.Success
        })

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(0, closesDuringBody, "the lease stays open while the body runs")
        assertEquals(1, scope.closes, "the lease is released exactly once when the scope ends")
        assertEquals(
            SECRET,
            requests.single().shOptions.env["MY_SECRET"]?.materialize(),
            "the leased value reaches the child as its env overlay",
        )
        assertNoSecretPrinted()
    }

    @Test
    fun `a body failure stays primary when the cleanup also fails`() {
        scope.cleanup = CredentialScopeCleanup.Failed(
            orphanPaths = listOf(Path.of("/nonexistent/orphan")),
            message = "wipe failed",
        )

        val outcome = execute(BodyChildDispatcher {
            StepOutcome.Failure(PipelineFailure(FailureKind.USER, "child boom"))
        })

        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.USER, failure.failure.kind, "the body's kind survives")
        assertEquals("child boom", failure.failure.message, "the body's message survives")
        assertInstanceOf<CredentialCleanupFailure>(
            failure.failure.cause,
            "the cleanup failure rides as the cause, not as the verdict",
        )
        assertEquals(1, scope.closes, "the lease is released exactly once even on double failure")
        assertNoSecretPrinted(failure.failure.message)
    }

    @Test
    fun `a cancelled body still releases the lease exactly once and prints no secret`() {
        assertThrows(CancellationException::class.java) {
            execute(BodyChildDispatcher { throw CancellationException("parent gone") })
        }

        assertEquals(1, scope.closes, "cancellation out of the body releases the lease")
        assertNoSecretPrinted()
    }

    @Test
    fun `a refused lease runs no child and reports the refusal once`() {
        refused = true
        val dispatched = mutableListOf<StepDispatchRequest>()

        val outcome = execute(BodyChildDispatcher { request ->
            dispatched.add(request)
            StepOutcome.Success
        })

        assertTrue(dispatched.isEmpty(), "no child may run under a lease that was refused")
        val failure = assertInstanceOf<StepOutcome.Failure>(outcome)
        assertEquals(FailureKind.INFRASTRUCTURE, failure.failure.kind)
        assertEquals("store down", failure.failure.message)
        val published = sink.events.filterIsInstance<StepFailed>().single()
        assertEquals("withcredentials", published.stepType)
        assertEquals("store down", published.message)
        assertEquals(0, scope.closes, "nothing was acquired, so nothing is released")
        assertNoSecretPrinted(failure.failure.message)
    }

    private fun assertNoSecretPrinted(vararg extraTexts: String) {
        assertTrue(
            sink.events.none { it.toString().contains(SECRET) },
            "no event may carry the secret value",
        )
        extraTexts.forEach { text ->
            assertFalse(text.contains(SECRET), "no outcome text may carry the secret value")
        }
    }

    private class FakeScope : AcquiredCredentialScope {
        var closes = 0
        var cleanup: CredentialScopeCleanup = CredentialScopeCleanup.Cleaned

        override val env: Map<String, SecretHandle> = mapOf("MY_SECRET" to SecretHandle.plain(SECRET))
        override val credentials: List<CredentialsId> = listOf(CredentialsId("my-cred"))

        override fun close(): CredentialScopeCleanup {
            closes++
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
    }
}
