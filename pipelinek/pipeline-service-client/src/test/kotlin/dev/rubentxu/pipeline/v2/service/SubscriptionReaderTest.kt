package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.events.identity.EventCursor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The street a line asks for, tried against the contract it replaces.
 *
 * The guarantee under trial is that the segregation moves nothing a consumer relies on:
 * a line that always decoded still decodes to the same street, an absent token still
 * asks for the street from its beginning, and a token of the other plane still never
 * opens the street it arrived in.
 */
class SubscriptionReaderTest {

    @Test
    fun `a historical events line decodes with the cursor it names`() {
        val cursor = EventCursor("run-1", 7L)

        val decoded = ServiceCodec.decode(eventsLine(cursor.encode()))

        assertEquals(
            ServiceDecoding.Subscribed(
                ServiceSubscriptionRequest.EventsFollow(ServiceProtocol.SCHEMA, "run-1", cursor),
                null,
            ),
            decoded,
            "the cursor travels decoded, so the street never has to distrust it",
        )
    }

    @Test
    fun `a historical output line decodes with the ordinal it names`() {
        val decoded = ServiceCodec.decode(outputLine("out-frame-ord-v1:12"))

        assertEquals(
            ServiceDecoding.Subscribed(
                ServiceSubscriptionRequest.OutputFollow(ServiceProtocol.SCHEMA, "run-1", 12L),
                null,
            ),
            decoded,
            "the ordinal travels decoded, and it is the position the street resumes from",
        )
    }

    @Test
    fun `absence is not rejection on either street`() {
        assertEquals(
            ServiceSubscriptionRequest.EventsFollow(ServiceProtocol.SCHEMA, "run-1", null),
            subscribed(ServiceCodec.decode(eventsLine(null))).request,
            "without a cursor the street starts at the first row the run ever wrote",
        )
        assertEquals(
            ServiceSubscriptionRequest.OutputFollow(ServiceProtocol.SCHEMA, "run-1", -1L),
            subscribed(ServiceCodec.decode(outputLine(null))).request,
            "without a token the street starts before the first frame of the run",
        )
    }

    @Test
    fun `an event cursor never opens the output street`() {
        val token = EventCursor("run-1", 7L).encode()

        assertEquals(
            ServiceRefusal.InvalidCursor(token, "out-frame-ord-v1"),
            refused(ServiceCodec.decode(outputLine(token))),
            "an event cursor is a position in a sequence, and the console street reads ordinals",
        )
    }

    @Test
    fun `a frame token never opens the events street`() {
        listOf("out-frame-ord-v1:12", "out-cursor-v1:run-1/op-1:40").forEach { token ->
            assertEquals(
                ServiceRefusal.InvalidCursor(token, "evt-cursor-v1"),
                refused(ServiceCodec.decode(eventsLine(token))),
                "a position in the wrong plane would advance the client to the wrong bytes",
            )
        }
    }

    @Test
    fun `a cursor of another run and a token that decodes to nothing are refused by name`() {
        val foreign = EventCursor("run-other", 7L).encode()

        assertEquals(
            ServiceRefusal.InvalidCursor(foreign, "evt-cursor-v1"),
            refused(ServiceCodec.decode(eventsLine(foreign))),
            "resuming from another run's cursor would skip the history of the run that WAS asked for",
        )
        listOf("not-a-cursor", "").forEach { token ->
            assertEquals(
                ServiceRefusal.InvalidCursor(token, "evt-cursor-v1"),
                refused(ServiceCodec.decode(eventsLine(token))),
                "a token that does not decode is not a position",
            )
        }
        listOf("not-a-cursor", "out-frame-ord-v1:-2", "out-frame-ord-v1:soon").forEach { token ->
            assertEquals(
                ServiceRefusal.InvalidCursor(token, "out-frame-ord-v1"),
                refused(ServiceCodec.decode(outputLine(token))),
                "an ordinal before the first frame is not a position either",
            )
        }
    }

    @Test
    fun `the ordinal at the first frame decodes and a street without a run is malformed`() {
        assertEquals(
            ServiceSubscriptionRequest.OutputFollow(ServiceProtocol.SCHEMA, "run-1", -1L),
            subscribed(ServiceCodec.decode(outputLine("out-frame-ord-v1:-1"))).request,
            "the position before the first frame is the beginning of the console",
        )
        listOf(
            """{"schema":"pipelinek.service/2","op":"events.follow"}""",
            """{"schema":"pipelinek.service/2","op":"output.follow"}""",
        ).forEach { line ->
            assertEquals(
                ServiceRefusal.MalformedRequest,
                refused(ServiceCodec.decode(line)),
                "a street without a run has no history to serve",
            )
        }
    }

    @Test
    fun `a street written by the codec decodes back to the same street`() {
        val events = ServiceSubscriptionRequest.EventsFollow(
            ServiceProtocol.SCHEMA,
            "run-1",
            EventCursor("run-1", 7L),
        )
        val eventsFromStart = ServiceSubscriptionRequest.EventsFollow(ServiceProtocol.SCHEMA, "run-1", null)
        val output = ServiceSubscriptionRequest.OutputFollow(ServiceProtocol.SCHEMA, "run-1", 12L)
        val outputFromStart = ServiceSubscriptionRequest.OutputFollow(ServiceProtocol.SCHEMA, "run-1", -1L)

        listOf(events, eventsFromStart, output, outputFromStart).forEach { request ->
            assertEquals(
                ServiceDecoding.Subscribed(request, "s3cr3t-credential"),
                ServiceCodec.decode(ServiceCodec.encode(request, "s3cr3t-credential")),
                "the line the client writes is the line the service reads",
            )
        }
        assertTrue(
            ServiceCodec.encode(eventsFromStart).contains("\"after\"").not(),
            "an events street asked for from the beginning names no cursor",
        )
        assertTrue(
            ServiceCodec.encode(outputFromStart).contains(""""after":"out-frame-ord-v1:-1""""),
            "an output street asked for from the beginning names the position before the first frame",
        )
    }

    private fun subscribed(decoded: ServiceDecoding): ServiceDecoding.Subscribed =
        assertInstanceOf(ServiceDecoding.Subscribed::class.java, decoded)

    private fun refused(decoded: ServiceDecoding): ServiceRefusal =
        assertInstanceOf(ServiceDecoding.Refused::class.java, decoded).refusal

    private fun eventsLine(after: String?): String =
        if (after == null) {
            """{"schema":"pipelinek.service/2","op":"events.follow","runId":"run-1"}"""
        } else {
            """{"schema":"pipelinek.service/2","op":"events.follow","runId":"run-1","after":"$after"}"""
        }

    private fun outputLine(after: String?): String =
        if (after == null) {
            """{"schema":"pipelinek.service/2","op":"output.follow","runId":"run-1"}"""
        } else {
            """{"schema":"pipelinek.service/2","op":"output.follow","runId":"run-1","after":"$after"}"""
        }
}
