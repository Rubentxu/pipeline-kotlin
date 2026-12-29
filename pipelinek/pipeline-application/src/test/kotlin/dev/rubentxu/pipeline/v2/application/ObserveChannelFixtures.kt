package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.application.observation.ObservationOutputPage
import dev.rubentxu.pipeline.v2.application.observation.ObservationOutputRead
import dev.rubentxu.pipeline.v2.application.observation.ObservationRecord
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EchoOutputCaptured
import dev.rubentxu.pipeline.v2.events.EventSlice
import dev.rubentxu.pipeline.v2.events.RunFinished
import dev.rubentxu.pipeline.v2.events.identity.EventCursor
import dev.rubentxu.pipeline.v2.output.OutputChannel
import dev.rubentxu.pipeline.v2.output.OutputFrame
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import dev.rubentxu.pipeline.v2.output.OutputTailState
import org.junit.jupiter.api.fail
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Instant

/** Shared lanes for the channel-separation rows: one echo event, stdout and stderr bytes. */
internal const val OBSERVE_RUN_ID: String = "run-1"
internal const val OBSERVE_ECHO_MARKER: String = "echo-marker-7f3a"
internal const val OBSERVE_STDOUT_MARKER: String = "stdout-marker-7f3a"
internal const val OBSERVE_STDERR_MARKER: String = "stderr-marker-7f3a"

internal fun observeParsed(vararg args: String): ObservationParseResult.Parsed =
    when (val result = CliObservationParser.parse(arrayOf(*args))) {
        is ObservationParseResult.Parsed -> result
        is ObservationParseResult.Rejected -> fail("the request was refused: ${result.error}")
    }

internal fun observeOutputRecord(ordinal: Long, text: String, channel: OutputChannel): ObservationRecord.Output {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val stream = if (channel == OutputChannel.STDOUT) "$OBSERVE_RUN_ID/op-1/stdout" else "$OBSERVE_RUN_ID/op-1/stderr"
    return ObservationRecord.Output(
        frame = OutputFrame(ordinal, OutputStreamId(stream), channel, 0L, bytes.size.toLong()),
        bytes = bytes,
        text = text,
    )
}

internal val observeLanes: ObserveLanes = ObserveFakeLanes(
    events = listOf(
        EchoOutputCaptured("evt-echo", OBSERVE_RUN_ID, 1L, Instant.EPOCH, 0, OBSERVE_ECHO_MARKER),
        RunFinished("evt-finished", OBSERVE_RUN_ID, 2L, Instant.EPOCH, "success", emptyList()),
    ),
    output = listOf(
        observeOutputRecord(0L, OBSERVE_STDOUT_MARKER, OutputChannel.STDOUT),
        observeOutputRecord(1L, OBSERVE_STDERR_MARKER, OutputChannel.STDERR),
    ),
)

/** Both lanes answered as functions of their cursors, so no store is opened. */
private class ObserveFakeLanes(
    private val events: List<DomainEvent>,
    private val output: List<ObservationRecord.Output>,
) : ObserveLanes {
    override val hasEventStore: Boolean = true
    override val hasOutputPlane: Boolean = true
    override fun eventsOf(runId: String): Sequence<DomainEvent> = events.asSequence()
    override fun outputOf(runId: String, afterOrdinal: Long, frameLimit: Int): ObservationOutputRead {
        val remaining = output.filter { it.frame.ordinal > afterOrdinal }
        val page = remaining.take(frameLimit)
        return ObservationOutputRead.Page(
            ObservationOutputPage(page, page.lastOrNull()?.frame?.ordinal ?: afterOrdinal, remaining.size > frameLimit),
        )
    }
    override fun tailOf(runId: String, tailBytes: Long): ObservationOutputRead? = null
    override fun eventSliceOf(runId: String, after: EventCursor?, limit: Int): EventSlice {
        val from = after?.lastSequence ?: 0L
        val page = events.filter { it.sequence > from }.take(limit)
        val next = page.lastOrNull()?.sequence ?: from
        return EventSlice(page, EventCursor(runId, next), events.any { it.sequence > next })
    }
    override fun outputTailsOf(runId: String): List<OutputTailState?> =
        listOf(OutputTailState.Sealed(output.maxOfOrNull { it.frame.to } ?: 0L))
}

/** A follow control that never stops the follow and never waits. */
internal object ObserveNeverStop : FollowControl {
    override fun shouldStop(): Boolean = false
    override fun idle() = Unit
}

/** The streams a verb writes to, captured separately. */
internal class ObserveCapturedStreams {
    private val outBytes = ByteArrayOutputStream()
    private val diagnosticBytes = ByteArrayOutputStream()
    val out: PrintStream = PrintStream(outBytes, true, Charsets.UTF_8.name())
    val diagnostics: PrintStream = PrintStream(diagnosticBytes, true, Charsets.UTF_8.name())
    val text: String get() = outBytes.toString(Charsets.UTF_8.name())
}
