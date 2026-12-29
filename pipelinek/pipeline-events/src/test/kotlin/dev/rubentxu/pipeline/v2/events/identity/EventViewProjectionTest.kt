package dev.rubentxu.pipeline.v2.events.identity

import dev.rubentxu.pipeline.v2.events.EchoOutputCaptured
import dev.rubentxu.pipeline.v2.events.RunFinished
import dev.rubentxu.pipeline.v2.events.RunStarted
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * The selection [EventViewProjection] promises per mode, over envelopes built
 * by the real [EnvelopeProjector]. The deprecated console mode selects
 * `EchoOutputCaptured` envelopes only: process stdout and stderr are not
 * events, so a filter over envelope kinds can never return them. The other
 * rows pin the neighbouring modes so this meaning cannot quietly move them.
 */
class EventViewProjectionTest {

    private val runId = "run-1"

    private val envelopes: List<PipelineEventEnvelope> = listOf(
        RunStarted(
            eventId = "evt-started",
            runId = runId,
            sequence = 1L,
            occurredAt = Instant.EPOCH,
            scriptPath = "pipeline.kts",
        ),
        EchoOutputCaptured(
            eventId = "evt-echo-1",
            runId = runId,
            sequence = 2L,
            occurredAt = Instant.EPOCH,
            stepIndex = 0,
            content = "first script message",
        ),
        EchoOutputCaptured(
            eventId = "evt-echo-2",
            runId = runId,
            sequence = 3L,
            occurredAt = Instant.EPOCH,
            stepIndex = 0,
            content = "second script message",
        ),
        RunFinished(
            eventId = "evt-finished",
            runId = runId,
            sequence = 4L,
            occurredAt = Instant.EPOCH,
            outcome = "success",
            diagnostics = emptyList(),
        ),
    ).map(EnvelopeProjector::project)

    private fun selected(mode: ViewMode): List<PipelineEventEnvelope> =
        EventViewProjection.project(envelopes, mode, OutputFormat.JSONL).map(EnvelopeCodec::decode)

    @Test
    @Suppress("DEPRECATION")
    fun `the deprecated console mode selects echo envelopes and nothing else`() {
        val selected = selected(ViewMode.CONSOLE)

        assertEquals(listOf("EchoOutputCaptured", "EchoOutputCaptured"), selected.map { it.kind })
        assertEquals(listOf(2L, 3L), selected.map { it.sequence })
    }

    @Test
    @Suppress("DEPRECATION")
    fun `the published console mode name still reads back`() {
        assertEquals(ViewMode.CONSOLE, ViewMode.entries.single { it.name == "CONSOLE" })
        assertEquals("CONSOLE", ViewMode.valueOf("CONSOLE").name)
    }

    @Test
    fun `the normal mode keeps lifecycle envelopes and drops echo`() {
        assertEquals(
            listOf("RunStarted", "RunFinished"),
            selected(ViewMode.NORMAL).map { it.kind },
        )
    }

    @Test
    fun `the events and full modes keep every envelope in order`() {
        val expected = listOf("RunStarted", "EchoOutputCaptured", "EchoOutputCaptured", "RunFinished")

        assertEquals(expected, selected(ViewMode.EVENTS).map { it.kind })
        assertEquals(expected, selected(ViewMode.FULL).map { it.kind })
    }

    @Test
    fun `the quiet mode keeps only the finished run`() {
        assertEquals(listOf("RunFinished"), selected(ViewMode.QUIET).map { it.kind })
    }
}
