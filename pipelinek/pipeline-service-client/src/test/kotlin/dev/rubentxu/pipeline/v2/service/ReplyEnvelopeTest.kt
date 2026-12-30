package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The envelope of a response, tried against the lines it replaces.
 *
 * The guarantee under trial is that the segregation moves nothing a consumer relies on:
 * a line written before it still reads as the line it always was, a response still
 * encodes to that same line, and each refusal keeps its kind and the facts its payload
 * carries. A line with no reading in this protocol answers absence —null— and never a
 * refusal nobody sent. The trip of EVERY refusal of the vocabulary through the public
 * codec lives in [ServiceRefusalRoundTripTest] and runs in the same lane; this class
 * tries the envelope itself, at the seam the segregation moved.
 */
class ReplyEnvelopeTest {

    @Test
    fun `a line written before the segregation still reads as the line it always was`() {
        assertEquals(ANSWERED, ServiceCodec.decodeLine(ANSWER_LINE))
        assertEquals(ANSWERED, ReplyEnvelope.decodeLine(ANSWER_LINE))
        assertEquals(REFUSED_UNKNOWN_RUN, ServiceCodec.decodeLine(REFUSED_UNKNOWN_RUN_LINE))
        assertEquals(REFUSED_UNKNOWN_RUN, ReplyEnvelope.decodeLine(REFUSED_UNKNOWN_RUN_LINE))
        assertEquals(REFUSED_HELD, ReplyEnvelope.decodeLine(REFUSED_HELD_LINE))
        assertEquals(RECORD, ServiceCodec.decodeLine(RECORD_LINE))
        assertEquals(RECORD, ReplyEnvelope.decodeLine(RECORD_LINE))
        assertEquals(END, ServiceCodec.decodeLine(END_LINE))
        assertEquals(END, ReplyEnvelope.decodeLine(END_LINE))
    }

    @Test
    fun `a response still encodes to the line it always wrote`() {
        assertEquals(ANSWER_LINE, ReplyEnvelope.encode(ServiceResponse.Answered(SCHEMA, ANSWER_RESULT)))
        assertEquals(
            REFUSED_UNKNOWN_RUN_LINE,
            ReplyEnvelope.encode(ServiceResponse.Refused(SCHEMA, ServiceRefusal.UnknownRun("run-1"))),
        )
        assertEquals(
            REFUSED_MALFORMED_LINE,
            ReplyEnvelope.encode(ServiceResponse.Refused(SCHEMA, ServiceRefusal.MalformedRequest)),
            "a refusal with no facts writes only its kind, as it always did",
        )
    }

    @Test
    fun `each refusal written by the envelope keeps its kind and its payload`() {
        REFUSALS.forEach { refusal ->
            val document = Json.parseToJsonElement(
                ReplyEnvelope.encode(ServiceResponse.Refused(SCHEMA, refusal)),
            ).jsonObject

            assertEquals(setOf("schema", "kind", "refusal"), document.keys, "the refused line, whole")
            val refusalDocument = document["refusal"]!!.jsonObject
            assertEquals(JsonPrimitive(refusal.kind), refusalDocument["kind"], "the kind '${refusal.kind}'")
            assertEquals(
                refusal.payload.keys + "kind",
                refusalDocument.keys,
                "every fact of '${refusal.kind}' and no other",
            )
            refusal.payload.forEach { (name, value) ->
                assertEquals(value, refusalDocument[name], "the payload of '${refusal.kind}' under '$name'")
            }
        }
    }

    @Test
    fun `the public codec delegates the envelope it keeps its name for`() {
        val responses = listOf(
            ServiceResponse.Answered(SCHEMA, ANSWER_RESULT),
            ServiceResponse.Refused(SCHEMA, ServiceRefusal.UnknownRun("run-1")),
            ServiceResponse.Refused(SCHEMA, ServiceRefusal.MalformedRequest),
        )
        responses.forEach { response ->
            assertEquals(ReplyEnvelope.encode(response), ServiceCodec.encode(response))
        }
        SAMPLE_LINES.forEach { line ->
            assertEquals(ReplyEnvelope.decodeLine(line), ServiceCodec.decodeLine(line), line)
        }
    }

    @Test
    fun `a line with no reading in this protocol answers absence, not a refusal`() {
        UNREADABLE_LINES.forEach { line ->
            assertNull(ReplyEnvelope.decodeLine(line), line)
            assertNull(ServiceCodec.decodeLine(line), line)
        }
    }

    @Test
    fun `a record that names no continuation reads as no more`() {
        val line = """{"schema":"pipelinek.service/2","kind":"record","cursor":"evt-1","record":{"n":1}}"""

        assertEquals(
            ServiceLine.Record("evt-1", buildJsonObject { put("n", JsonPrimitive(1)) }, hasMore = false),
            ReplyEnvelope.decodeLine(line),
        )
    }

    private companion object {
        const val SCHEMA: String = "pipelinek.service/2"

        val ANSWER_RESULT = buildJsonObject { put("runId", JsonPrimitive("run-1")) }
        val ANSWERED = ServiceLine.Answered(SCHEMA, ANSWER_RESULT)
        val REFUSED_UNKNOWN_RUN =
            ServiceLine.Refused(SCHEMA, ServiceRefusal.UnknownRun("run-1"))
        val REFUSED_HELD =
            ServiceLine.Refused(SCHEMA, ServiceRefusal.HeldByAnother("owner-1", 7L))
        val RECORD = ServiceLine.Record(
            "evt-1",
            buildJsonObject { put("n", JsonPrimitive(1)) },
            hasMore = true,
        )
        val END = ServiceLine.End(ServiceEndReason.TerminalObserved, "evt-9")

        const val ANSWER_LINE: String =
            """{"schema":"pipelinek.service/2","kind":"answer","result":{"runId":"run-1"}}"""
        const val REFUSED_UNKNOWN_RUN_LINE: String =
            """{"schema":"pipelinek.service/2","kind":"refused","refusal":{"kind":"unknown-run","runId":"run-1"}}"""
        const val REFUSED_HELD_LINE: String =
            """{"schema":"pipelinek.service/2","kind":"refused","refusal":{"kind":"held-by-another","heldBy":"owner-1","fencingToken":7}}"""
        const val REFUSED_MALFORMED_LINE: String =
            """{"schema":"pipelinek.service/2","kind":"refused","refusal":{"kind":"malformed-request"}}"""
        const val RECORD_LINE: String =
            """{"schema":"pipelinek.service/2","kind":"record","cursor":"evt-1","hasMore":true,"record":{"n":1}}"""
        const val END_LINE: String =
            """{"schema":"pipelinek.service/2","kind":"end","reason":"terminal-observed","cursor":"evt-9"}"""

        val REFUSALS: List<ServiceRefusal> = listOf(
            ServiceRefusal.UnknownRun("run-1"),
            ServiceRefusal.HeldByAnother("owner-1", 7L),
            ServiceRefusal.UnknownRunOperation("op-1", 2),
            ServiceRefusal.CursorBeyondTail("run-1", 40L, 12L),
            ServiceRefusal.RunStartRefused("child-not-started", "the launcher is gone"),
            ServiceRefusal.MalformedRequest,
        )

        val UNREADABLE_LINES: List<String> = listOf(
            "not json at all",
            "[]",
            """{"schema":"pipelinek.service/2"}""",
            """{"schema":"pipelinek.service/2","kind":"mystery"}""",
            """{"schema":"pipelinek.service/2","kind":"answer"}""",
            """{"schema":"pipelinek.service/2","kind":"answer","result":5}""",
            """{"schema":"pipelinek.service/2","kind":"refused"}""",
            """{"schema":"pipelinek.service/2","kind":"refused","refusal":{"kind":"never-heard-of-it"}}""",
            """{"schema":"pipelinek.service/2","kind":"record","record":{}}""",
            """{"schema":"pipelinek.service/2","kind":"end","reason":"vanished","cursor":"evt-1"}""",
        )

        val SAMPLE_LINES: List<String> = listOf(
            ANSWER_LINE,
            REFUSED_UNKNOWN_RUN_LINE,
            REFUSED_HELD_LINE,
            REFUSED_MALFORMED_LINE,
            RECORD_LINE,
            END_LINE,
        ) + UNREADABLE_LINES
    }
}
