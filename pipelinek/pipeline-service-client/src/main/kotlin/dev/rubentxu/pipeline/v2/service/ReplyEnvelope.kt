package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The envelope a response travels in: how a [ServiceResponse] becomes a line and how a line
 * is read back as a [ServiceLine].
 *
 * Only this tramo is decided here: the `kind` words of an answer line, the refusal document
 * —its kind and the facts it carries— and the reading of a whole line by its kind. What is
 * not decided here is stated once, at the dispatch: the verb that opens a REQUEST line is
 * still dispatched by [ServiceCodec], and the record and end lines are written by
 * [ServiceCodec.encodeRecord] and [ServiceCodec.encodeEnd]; this reader reads them by the
 * same kind words they were written with, so the client reads one envelope whole.
 *
 * ## Each refusal keeps its kind and its payload
 *
 * A refusal travels as its kind and the facts its payload carries, written here and read by
 * [ServiceRefusalWire], so a client that reads the kind knows what to do and a client that
 * reads the facts knows what it was refused about. Neither half is optional: a document
 * that loses the payload refuses the client the reason, and a document that loses the kind
 * refuses it the name.
 *
 * ## Absence is not rejection
 *
 * A line that is not JSON, is not an object, or names no kind this protocol writes reads as
 * null: there is no reading of it, and the caller names the fact. A line whose kind is
 * `refused` and whose document this protocol can read is a refusal that ARRIVED, and reads
 * as [ServiceLine.Refused]. Keeping the two apart matters because the first answer is a
 * fact about the line and the second is a fact about the service, and collapsing them
 * would either report every foreign line as a service refusal or refuse a line nobody read.
 */
internal object ReplyEnvelope {

    /**
     * The line [response] travels as.
     *
     * The schema travels in every line, and the `kind` says what the line IS:
     * an answer, a refusal, a record of a street, or the end of a street. The
     * discriminator is a WORD and not a boolean, because a protocol with a
     * boolean and a word is a protocol with two rules, and because a client
     * reads a word without having to know which of two shapes it is reading.
     *
     * The refusal carries its own facts besides its kind: a client that reads
     * the kind knows what to do, and a client that reads the facts knows what
     * it was refused about.
     */
    fun encode(response: ServiceResponse): String {
        val document = when (response) {
            is ServiceResponse.Answered -> buildJsonObject {
                put("schema", JsonPrimitive(response.schema))
                put("kind", JsonPrimitive("answer"))
                put("result", response.result)
            }
            is ServiceResponse.Refused -> buildJsonObject {
                put("schema", JsonPrimitive(response.schema))
                put("kind", JsonPrimitive("refused"))
                put("refusal", refusalDocument(response.refusal))
            }
        }
        return Json.encodeToString(JsonObject.serializer(), document)
    }

    /**
     * What [line] is, read by a client.
     *
     * `null` when the line is not one of this protocol's four kinds. The
     * client turns that into a named negative: a client that read a foreign
     * line as an answer would report a success that never happened.
     */
    fun decodeLine(line: String): ServiceLine? {
        val parsed = try {
            Json.parseToJsonElement(line)
        } catch (_: Exception) {
            return null
        }
        val document = parsed as? JsonObject ?: return null
        return when (document["kind"]?.jsonPrimitive?.contentOrNull) {
            "answer" -> {
                val schema = document["schema"]?.jsonPrimitive?.contentOrNull ?: return null
                val result = document["result"] as? JsonObject ?: return null
                ServiceLine.Answered(schema, result)
            }
            "refused" -> {
                val schema = document["schema"]?.jsonPrimitive?.contentOrNull ?: return null
                val refusal = (document["refusal"] as? JsonObject)?.let { ServiceRefusalWire.decode(it) } ?: return null
                ServiceLine.Refused(schema, refusal)
            }
            "record" -> {
                val cursor = document["cursor"]?.jsonPrimitive?.contentOrNull ?: return null
                val record = document["record"] as? JsonObject ?: return null
                val hasMore = document["hasMore"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                ServiceLine.Record(cursor, record, hasMore)
            }
            "end" -> {
                val word = document["reason"]?.jsonPrimitive?.contentOrNull ?: return null
                val reason = ServiceEndReason.entries.firstOrNull { it.word == word } ?: return null
                val cursor = document["cursor"]?.jsonPrimitive?.contentOrNull ?: return null
                ServiceLine.End(reason, cursor)
            }
            else -> null
        }
    }

    /**
     * The document a refusal travels as: its kind and the facts it carries.
     */
    private fun refusalDocument(refusal: ServiceRefusal): JsonObject = buildJsonObject {
        put("kind", JsonPrimitive(refusal.kind))
        refusal.payload.forEach { (name, value) -> put(name, value) }
    }
}
