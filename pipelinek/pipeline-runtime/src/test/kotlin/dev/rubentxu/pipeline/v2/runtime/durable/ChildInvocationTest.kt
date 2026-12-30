package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.BoundPurpose
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.ExecutionContext
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.credentials.FileBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.CredentialUsed
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.runtime.LiveSpanParent
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import java.nio.file.Path
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The invocation of a scoped body's children, driven through its port.
 *
 * ## THE GUARANTEE
 *
 * Children are dispatched in declaration order, each under the path
 * `parent + BlockSegment(index, pluginStepId)`, and the first failure or
 * unstable verdict ends the body without dispatching the next child. A
 * credential use is announced once per lease binding after that child's
 * dispatch and before its verdict stops the body. A retry attempt or a
 * wait-until poll that delegates here therefore keeps its order, and a
 * success is never repeated by this loop: repeating is the caller's
 * attempt decision, taken on the outcome this loop returns.
 *
 * ## WHY THIS INSTRUMENT
 *
 * The dispatcher is replaced by a scripted double of the port, because the
 * question is what the iteration does with each verdict, in which order,
 * and what it announces — not whether a child step works. The error rows
 * script the failure through that double and assert the following child
 * is never dispatched. The equivalence row then runs the same scenario
 * through the real consumer, [BodyExecutionEngine.invokeBodyChildren],
 * and asserts the dispatch requests, the announced events and the outcome
 * are the ones the direct invocation produced. The clock never moves and
 * the id generators start fresh on both sides, so the compared events
 * carry the same ids and instants.
 */
class ChildInvocationTest {

    @Test
    fun `children are dispatched in declaration order under their deterministic paths`() {
        val dispatcher = ScriptedDispatcher(listOf(StepOutcome.Success, StepOutcome.Success, StepOutcome.Success))

        val outcome = runBlocking {
            invocation(RecordingEventSink()).invoke(
                block = blockWithChildren("sh", "echo", "sh"),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                dispatcher = dispatcher,
            )
        }

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(
            listOf(StepId("child-0"), StepId("child-1"), StepId("child-2")),
            dispatcher.requests.map { it.step.id },
        )
        assertEquals(
            listOf("sh", "echo", "sh").mapIndexed { index, kind ->
                parentPath() + BlockSegment(index, PluginStepId(kind))
            },
            dispatcher.requests.map { it.bodyPath },
        )
        val first = dispatcher.requests.first()
        assertEquals(RUN_ID, first.runId)
        assertEquals("build", first.stageName)
        assertEquals(2, first.stageIndex)
        assertEquals(4, first.stepIndex)
        assertEquals(options(), first.shOptions)
        assertEquals(spanScope(), first.spanScope)
    }

    @Test
    fun `a body with no children succeeds without dispatching`() {
        val dispatcher = ScriptedDispatcher(emptyList())

        val outcome = runBlocking {
            invocation(RecordingEventSink()).invoke(
                block = blockWithChildren(),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                dispatcher = dispatcher,
            )
        }

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(emptyList<StepDispatchRequest>(), dispatcher.requests)
    }

    @Test
    fun `a failing child ends the body and the next child is never dispatched`() {
        val failure = failure("the child refused")
        val dispatcher = ScriptedDispatcher(listOf(StepOutcome.Success, failure, StepOutcome.Success))

        val outcome = runBlocking {
            invocation(RecordingEventSink()).invoke(
                block = blockWithChildren("sh", "sh", "sh"),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                dispatcher = dispatcher,
            )
        }

        assertEquals(failure, outcome)
        assertEquals(
            listOf(StepId("child-0"), StepId("child-1")),
            dispatcher.requests.map { it.step.id },
            "the body stopped on the first failure",
        )
    }

    @Test
    fun `an unstable child ends the body and travels back unchanged`() {
        val dispatcher = ScriptedDispatcher(listOf(StepOutcome.Unstable, StepOutcome.Success))

        val outcome = runBlocking {
            invocation(RecordingEventSink()).invoke(
                block = blockWithChildren("sh", "sh"),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                dispatcher = dispatcher,
            )
        }

        assertEquals(StepOutcome.Unstable, outcome)
        assertEquals(1, dispatcher.requests.size, "no child runs after the unstable verdict")
    }

    @Test
    fun `credential uses are announced after each dispatch and before a failure stops the body`() {
        val trace = mutableListOf<String>()
        val sink = RecordingEventSink(trace)
        val dispatcher = ScriptedDispatcher(
            outcomes = listOf(StepOutcome.Success, failure("the child refused")),
            trace = trace,
        )

        val outcome = runBlocking {
            invocation(sink).invoke(
                block = blockWithChildren("sh", "sh"),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                leaseBindings = listOf(
                    StringBindingSpec(CredentialsId("cred-string"), "TOKEN"),
                    FileBindingSpec(CredentialsId("cred-file"), "KEY_FILE"),
                ),
                dispatcher = dispatcher,
            )
        }

        assertInstanceOf(StepOutcome.Failure::class.java, outcome)
        // Dispatch first, then one announcement per binding for that child, in
        // binding order — including for the child whose failure ends the body,
        // because the announcement precedes the verdict in the iteration.
        assertEquals(
            listOf(
                "dispatch:child-0",
                "used:cred-string:0:API_KEY",
                "used:cred-file:0:FILE",
                "dispatch:child-1",
                "used:cred-string:1:API_KEY",
                "used:cred-file:1:FILE",
            ),
            trace,
        )
        assertEquals(
            listOf(BoundPurpose.API_KEY, BoundPurpose.FILE, BoundPurpose.API_KEY, BoundPurpose.FILE),
            sink.events.filterIsInstance<CredentialUsed>().map { it.purpose },
        )
    }

    @Test
    fun `cancelling the dispatch propagates and launches no further child`() {
        val sink = RecordingEventSink()
        val requests = mutableListOf<StepDispatchRequest>()
        val cancelling = BodyChildDispatcher { request ->
            requests += request
            throw CancellationException("parent gone")
        }

        val thrown = try {
            runBlocking {
                invocation(sink).invoke(
                    block = blockWithChildren("sh", "sh"),
                    runId = RUN_ID,
                    stageName = "build",
                    stageIndex = 2,
                    stepIndex = 4,
                    childShOptions = options(),
                    parentBodyPath = parentPath(),
                    spanScope = spanScope(),
                    leaseBindings = listOf(StringBindingSpec(CredentialsId("cred-string"), "TOKEN")),
                    dispatcher = cancelling,
                )
            }
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }

        assertNotNull(thrown, "the cancellation reaches the caller instead of becoming an outcome")
        assertTrue(thrown is CancellationException)
        assertEquals(1, requests.size, "the cancelled dispatch was the last one launched")
        assertEquals(
            emptyList<DomainEvent>(),
            sink.events,
            "no credential use is announced for a dispatch that never returned",
        )
    }

    @Test
    fun `the engine entry delegates to the same invocation a direct call performs`() {
        val failure = failure("the child refused")
        val bindings = listOf(StringBindingSpec(CredentialsId("cred-string"), "TOKEN"))
        val block = blockWithChildren("sh", "sh")

        val directSink = RecordingEventSink()
        val directDispatcher = ScriptedDispatcher(listOf(StepOutcome.Success, failure))
        val directOutcome = runBlocking {
            invocation(directSink).invoke(
                block = block,
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                leaseBindings = bindings,
                dispatcher = directDispatcher,
            )
        }

        val engineSink = RecordingEventSink()
        val engineDispatcher = ScriptedDispatcher(listOf(StepOutcome.Success, failure))
        val engineOutcome = runBlocking {
            engine(engineSink).invokeBodyChildren(
                block = block,
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                leaseBindings = bindings,
                dispatcher = engineDispatcher,
            )
        }

        assertEquals(directOutcome, engineOutcome)
        assertEquals(directDispatcher.requests, engineDispatcher.requests)
        assertEquals(directSink.events, engineSink.events)
    }

    @Test
    fun `a retry that fails once then succeeds keeps attempt order and does not repeat the success`() {
        val dispatcher = ScriptedDispatcher(listOf(failure("first attempt"), StepOutcome.Success))

        val outcome = runBlocking {
            engine(RecordingEventSink()).executeScope3b(
                scope = BlockShellScope.Retry(maxAttempts = 3),
                block = blockWithChildren("sh"),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                dispatcher = dispatcher,
                bodyInvokerAdapter = BodyInvokerAdapter(),
            )
        }

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(
            listOf(1, 2).map { attempt ->
                parentPath() + BlockSegment(attempt, PluginStepId("retry-attempt")) +
                    BlockSegment(0, PluginStepId("sh"))
            },
            dispatcher.requests.map { it.bodyPath },
            "one dispatch per attempt, in attempt order, and none after the success",
        )
    }

    @Test
    fun `a wait until poll that fails then succeeds keeps poll order and does not poll again`() {
        val dispatcher = ScriptedDispatcher(listOf(failure("not yet"), StepOutcome.Success))

        val outcome = runBlocking {
            engine(RecordingEventSink()).executeWaitUntilInline(
                scope = BlockShellScope.WaitUntilScope(initialRecurrencePeriod = 0L, maxBackoffMs = 60_000L),
                block = blockWithChildren("sh"),
                runId = RUN_ID,
                stageName = "build",
                stageIndex = 2,
                stepIndex = 4,
                childShOptions = options(),
                parentBodyPath = parentPath(),
                spanScope = spanScope(),
                dispatcher = dispatcher,
            )
        }

        assertEquals(StepOutcome.Success, outcome)
        assertEquals(
            listOf(1, 2).map { poll ->
                parentPath() + BlockSegment(poll, PluginStepId("wait-until-poll")) +
                    BlockSegment(0, PluginStepId("sh"))
            },
            dispatcher.requests.map { it.bodyPath },
            "one dispatch per poll, in poll order, and none after the satisfying poll",
        )
    }

    // --- the fixtures ------------------------------------------------------

    private fun invocation(sink: RecordingEventSink): ChildInvocation = ChildInvocation(
        eventSink = sink,
        clock = FixedClock,
        idGenerator = SequentialIdGenerator(),
    )

    private fun engine(sink: RecordingEventSink): BodyExecutionEngine = BodyExecutionEngine(
        eventSink = sink,
        clock = FixedClock,
        idGenerator = SequentialIdGenerator(),
        telemetry = NoopPipelineTelemetry,
    )

    private fun failure(message: String): StepOutcome =
        StepOutcome.Failure(PipelineFailure(FailureKind.SCRIPT, message))

    private fun options(): ShOptions = ShOptions(
        // The seam never touches the filesystem; the path is a value, and the
        // scenario needs no workspace.
        workspaceRoot = Path.of("/nonexistent/pipelinek-workspace"),
        captureStdout = false,
        timeoutMs = null,
        env = emptyMap(),
    )

    private fun spanScope(): SpanScope = SpanScope(ExecutionContext.EMPTY, LiveSpanParent.Root)

    private fun parentPath(): List<BlockSegment> = listOf(BlockSegment(0, PluginStepId("body")))

    /** A block whose body holds the given children, in declaration order. */
    private fun blockWithChildren(vararg kinds: String): BlockStepNode = BlockStepNode(
        id = StepId("body"),
        pluginStepId = PluginStepId("core.block"),
        payload = VersionedStepPayload(schemaVersion = "1", encoded = "{}"),
        body = kinds.mapIndexed { index, kind ->
            OpaqueStepNode(
                id = StepId("child-$index"),
                pluginStepId = PluginStepId(kind),
                payload = VersionedStepPayload(schemaVersion = "1", encoded = "{}"),
            )
        },
    )

    /**
     * The port, replaced by a script.
     *
     * Each dispatch consumes the next scripted outcome and keeps the request
     * it was handed; a dispatch beyond the script is a failure of the row,
     * because the iteration launched a child nobody scripted.
     */
    private class ScriptedDispatcher(
        outcomes: List<StepOutcome>,
        private val trace: MutableList<String>? = null,
    ) : BodyChildDispatcher {

        private val remaining: MutableList<StepOutcome> = outcomes.toMutableList()

        val requests: MutableList<StepDispatchRequest> = mutableListOf()

        override suspend fun dispatchChild(request: StepDispatchRequest): StepOutcome {
            requests += request
            trace?.add("dispatch:${request.step.id.value}")
            check(remaining.isNotEmpty()) { "child launched beyond the scripted outcomes" }
            return remaining.removeAt(0)
        }
    }

    /** A clock that never moves; the rows assert on order and verdicts, not on instants. */
    private object FixedClock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    /** An event sink that keeps whatever it is given, in order. */
    private class RecordingEventSink(
        private val trace: MutableList<String>? = null,
    ) : EventSink {

        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events += event
            if (event is CredentialUsed) {
                trace?.add("used:${event.credentialsId.value}:${event.stepIndex}:${event.purpose}")
            }
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private companion object {
        val RUN_ID = RunId("run-1")
    }
}
