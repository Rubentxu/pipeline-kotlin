package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.events.identity.EventCursor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive

/**
 * The reading and writing of a request for a street: the continuation token a
 * client offers when it asks to resume, and the position it resumes from.
 *
 * Only this tramo is decided here: the run the street is about, the `after`
 * field as it stands on the line, and the token it carries against the family
 * of the street it was offered to. Whether the run exists, whether the
 * position is past the tail and whether the caller may watch are rules, and
 * the service refuses them by name. The verb that opens the line is still
 * dispatched by [ServiceCodec]: this reader receives a line whose operation
 * is already known and returns the decision — the street it asks for, or its
 * refusal — and the caller performs the effect.
 *
 * ## Two tokens, two planes, no conversion between them
 *
 * An events cursor names a position in a run's history; a frame ordinal names
 * a position in a run's console. They share a field name and nothing else, so
 * this reader has one decode per street and no shared token parser: a token
 * is read by the decoder of the street it arrived in, or it is refused by
 * that family's name. An event cursor offered to the output street never
 * opens it, and a frame token offered to the events street never opens that
 * one either. There is no path from one type to the other because there is
 * no conversion to take.
 *
 * ## Absence is not rejection
 *
 * A line without `after` asks for the street from its beginning: no cursor
 * for the events, the position before the first frame for the output. A line
 * whose `after` holds a token the family does not admit — another plane's
 * token, a token that decodes to nothing, or a cursor naming another run —
 * is refused as [ServiceRefusal.InvalidCursor] with the family it should
 * have offered. Keeping the two apart matters because the first answer is a
 * fact about the request and the second is a refusal about the line, and
 * collapsing them would either refuse every street asked for from the
 * beginning or accept a position nobody read.
 */
internal object SubscriptionReader {

    /** The family of the cursor the events street resumes from. */
    private const val EVENT_CURSOR_FAMILY: String = "evt-cursor-v1"

    /** The family of the cursor the output street resumes from. */
    private val FRAME_ORDINAL_FAMILY: String = FrameOrdinalToken.PREFIX

    /** The position before the first frame of a run. */
    private const val FIRST_FRAME_ORDINAL: Long = -1L

    /**
     * The events street this line asks for.
     *
     * The cursor is decoded HERE and not in the street, because a cursor that
     * does not belong is a fact about the REQUEST, and the client that sent
     * it has to be told before the street opens.
     */
    fun decodeEventsFollow(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val runId = request.runId()
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val token = request.text("after") ?: return subscribed(
            ServiceSubscriptionRequest.EventsFollow(schema, runId, null),
            credential,
        )
        val cursor = EventCursor.decode(token)
            ?: return ServiceDecoding.Refused(
                ServiceRefusal.InvalidCursor(token, EVENT_CURSOR_FAMILY),
            )
        if (cursor.runId != runId) {
            // The cursor names a run this street is not. Resuming from it would
            // skip the history of the run that WAS asked for, silently.
            return ServiceDecoding.Refused(
                ServiceRefusal.InvalidCursor(token, EVENT_CURSOR_FAMILY),
            )
        }
        return subscribed(ServiceSubscriptionRequest.EventsFollow(schema, runId, cursor), credential)
    }

    /**
     * The output street this line asks for.
     */
    fun decodeOutputFollow(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val runId = request.runId()
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val token = request.text("after")
            ?: return subscribed(
                ServiceSubscriptionRequest.OutputFollow(schema, runId, FIRST_FRAME_ORDINAL),
                credential,
            )
        val ordinal = FrameOrdinalToken.decode(token)
            ?: return ServiceDecoding.Refused(
                ServiceRefusal.InvalidCursor(token, FRAME_ORDINAL_FAMILY),
            )
        return subscribed(ServiceSubscriptionRequest.OutputFollow(schema, runId, ordinal), credential)
    }

    /** Writes the `events.follow` fields of [request] into this document. */
    fun JsonObjectBuilder.putEventsFollow(request: ServiceSubscriptionRequest.EventsFollow) {
        put("op", JsonPrimitive("events.follow"))
        put("runId", JsonPrimitive(request.runId))
        request.after?.let { put("after", JsonPrimitive(it.encode())) }
    }

    /** Writes the `output.follow` fields of [request] into this document. */
    fun JsonObjectBuilder.putOutputFollow(request: ServiceSubscriptionRequest.OutputFollow) {
        put("op", JsonPrimitive("output.follow"))
        put("runId", JsonPrimitive(request.runId))
        put("after", JsonPrimitive(FrameOrdinalToken.encode(request.after)))
    }

    /**
     * The decoding of a street's request.
     */
    private fun subscribed(request: ServiceSubscriptionRequest, credential: String?): ServiceDecoding =
        ServiceDecoding.Subscribed(request, credential)
}
