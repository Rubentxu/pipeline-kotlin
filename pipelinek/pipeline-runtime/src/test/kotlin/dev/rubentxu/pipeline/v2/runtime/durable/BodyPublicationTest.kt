package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.CatchErrorBuildResult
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
import dev.rubentxu.pipeline.v2.domain.step.BodyOutcomeFold
import dev.rubentxu.pipeline.v2.events.CatchErrorTriggered
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StageMarkedUnstable
import dev.rubentxu.pipeline.v2.runtime.CoreWorkflowControlInput
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import java.nio.file.Path
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The publication of a folding body at its own seam.
 *
 * The claim under trial is the composition children outcome -> folded outcome
 * plus its publications: the children run once through the real child loop,
 * the fold decides the scope's outcome from the outcome they produced, and
 * the events the fold declared reach the sink exactly once, in declaration
 * order, stamped by the injected clock and id source. A sink that refuses
 * the publication surfaces its failure instead of a fabricated outcome.
 */
class BodyPublicationTest {

    private val sink = RecordingEventSink()
    private var dispatched = 0

    private fun publication(sink: EventSink = this.sink): BodyPublication = BodyPublication(
        eventSink = sink,
        clock = FixedClock,
        idGenerator = SequentialIdGenerator(),
    )

    private fun runChildren(bodyOutcome: StepOutcome, sink: EventSink = this.sink): StepOutcome =
        runBlocking {
            val engine = BodyExecutionEngine(
                eventSink = sink,
                clock = FixedClock,
                idGenerator = SequentialIdGenerator(),
                telemetry = NoopPipelineTelemetry,
            )
            engine.invokeBodyChildren(
                block = block(),
                runId = RunId("run-1"),
                stageName = "build",
                stageIndex = 0,
                stepIndex = 0,
                childShOptions = ShOptions(
                    workspaceRoot = Path.of("/nonexistent/pipelinek-workspace"),
                    captureStdout = false,
                    timeoutMs = null,
                    env = mapOf("PATH" to SecretHandle.plain("/usr/bin")),
                ),
                parentBodyPath = emptyList(),
                spanScope = SpanScope.EMPTY,
                dispatcher = BodyChildDispatcher {
                    dispatched++
                    bodyOutcome
                },
            )
        }

    private fun publish(
        fold: BodyOutcomeFold,
        bodyOutcome: StepOutcome,
        build: CatchErrorBuildResult,
        stage: CatchErrorBuildResult = build,
        message: String? = "aviso",
        sink: EventSink = this.sink,
    ): StepOutcome = publication(sink).publish(
        fold = BodyExecutionProjection.Folding(
            fold = fold,
            contract = CoreWorkflowControlInput(
                fold = fold,
                buildResult = build,
                stageResult = stage,
                message = message,
                catchInterruptions = false,
            ),
        ),
        bodyOutcome = bodyOutcome,
        runId = RunId("run-1"),
        stageName = "build",
    )

    private fun block() = BlockStepNode(
        id = StepId("control-body-0"),
        pluginStepId = PluginStepId("core.catchError"),
        payload = VersionedStepPayload(schemaVersion = "dsl-v1", encoded = "{}"),
        body = listOf(
            OpaqueStepNode(
                id = StepId("child-0"),
                pluginStepId = PluginStepId("core.sh"),
                payload = VersionedStepPayload(schemaVersion = "dsl-v1", encoded = "{}"),
            ),
        ),
    )

    private fun failure(): StepOutcome.Failure = StepOutcome.Failure(
        PipelineFailure(FailureKind.SCRIPT, "child boom"),
    )

    @Test
    fun `a caught failure is absorbed and published exactly once`() {
        val childrenOutcome = runChildren(failure())

        val outcome = publish(
            fold = BodyOutcomeFold.CONTAINMENT,
            bodyOutcome = childrenOutcome,
            build = CatchErrorBuildResult.Success,
            stage = CatchErrorBuildResult.Unstable,
        )

        assertEquals(1, dispatched, "the children run once through the real child loop")
        assertEquals(StepOutcome.Success, outcome)
        val published = sink.events.filterIsInstance<CatchErrorTriggered>().single()
        assertEquals(1, sink.events.size, "one publication, appended once: nothing is duplicated")
        assertEquals(CatchErrorBuildResult.Success, published.buildResult)
        assertEquals(CatchErrorBuildResult.Unstable, published.stageResult)
        assertEquals("aviso", published.message)
        assertEquals("run-1", published.runId)
        assertEquals("build", published.stageName)
        assertEquals(0L, published.sequence)
        assertEquals(FixedClock.now(), published.occurredAt)
        assertTrue(published.eventId.isNotBlank(), "the publication carries a fresh event id")
    }

    @Test
    fun `a decoration publishes the caught failure before the degradation`() {
        val childrenOutcome = runChildren(failure())

        val outcome = publish(
            fold = BodyOutcomeFold.OUTPUT_DECORATION,
            bodyOutcome = childrenOutcome,
            build = CatchErrorBuildResult.Unstable,
        )

        assertEquals(StepOutcome.Unstable, outcome)
        assertEquals(
            listOf("CatchErrorTriggered", "StageMarkedUnstable"),
            sink.events.map { it.kind },
            "the publications follow the order the fold declared them",
        )
        val degraded = sink.events.filterIsInstance<StageMarkedUnstable>().single()
        assertEquals("aviso", degraded.message)
        assertEquals("build", degraded.stageName)
        assertEquals(FixedClock.now(), degraded.occurredAt)
        val caught = sink.events.filterIsInstance<CatchErrorTriggered>().single()
        assertTrue(caught.eventId != degraded.eventId, "each publication carries its own event id")
    }

    @Test
    fun `a containment that caught nothing publishes nothing`() {
        val childrenOutcome = runChildren(StepOutcome.Success)

        val outcome = publish(
            fold = BodyOutcomeFold.CONTAINMENT,
            bodyOutcome = childrenOutcome,
            build = CatchErrorBuildResult.Success,
        )

        assertEquals(StepOutcome.Success, outcome)
        assertTrue(sink.events.isEmpty(), "a scope that saw no failure has nothing to announce")
    }

    @Test
    fun `a decoration degrades the stage even when the children succeeded`() {
        val childrenOutcome = runChildren(StepOutcome.Success)

        val outcome = publish(
            fold = BodyOutcomeFold.OUTPUT_DECORATION,
            bodyOutcome = childrenOutcome,
            build = CatchErrorBuildResult.Unstable,
        )

        assertEquals(StepOutcome.Unstable, outcome)
        assertEquals(listOf("StageMarkedUnstable"), sink.events.map { it.kind })
    }

    @Test
    fun `a sink that refuses the publication surfaces the failure`() {
        val failing = FailingEventSink()

        assertThrows(IllegalStateException::class.java) {
            publish(
                fold = BodyOutcomeFold.CONTAINMENT,
                bodyOutcome = failure(),
                build = CatchErrorBuildResult.Success,
                sink = failing,
            )
        }

        assertEquals(1, failing.attempts, "the publication was attempted once and its failure is not dressed as an outcome")
    }

    private class RecordingEventSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private class FailingEventSink : EventSink {
        var attempts = 0

        override fun append(event: DomainEvent) {
            attempts++
            throw IllegalStateException("sink down")
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = emptySequence()
    }

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(1_700_000_000_000L)
    }
}
