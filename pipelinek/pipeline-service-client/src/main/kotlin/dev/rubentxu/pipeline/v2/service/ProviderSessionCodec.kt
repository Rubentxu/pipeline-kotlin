package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * The decoding and encoding of the operations of a configuration provider session.
 *
 * Only the SHAPE of a line is decided here: a name, an id, a revision, a wait within the
 * protocol bound and an object of primitive values. Whether the provider name is legal, whether
 * the session is alive, whether a key is labelled as a secret and whether each value matches the
 * type that was declared are rules, and the service refuses them by name.
 */
internal object ProviderSessionCodec {

    private const val OP_REGISTER = "config.provider.register"
    private const val OP_POLL = "config.provider.poll"
    private const val OP_ANSWER = "config.provider.answer"
    private const val OP_CLOSE = "config.provider.close"

    /**
     * Decodes the operations of a configuration provider session, delegating to the tool
     * provider wire when [op] is none of them.
     */
    fun decode(
        op: String,
        request: JsonObject,
        schema: String,
        credential: String?,
    ): ServiceDecoding = when (op) {
        OP_REGISTER -> decodeRegister(request, schema, credential)
        OP_POLL -> decodePoll(request, schema, credential)
        OP_ANSWER -> decodeAnswer(request, schema, credential)
        OP_CLOSE -> {
            val sessionId = request.providerField("sessionId")
            if (sessionId == null) {
                ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            } else {
                ServiceDecoding.Decoded(ServiceRequest.ProviderClose(schema, sessionId), credential)
            }
        }
        else -> ToolProviderWire.decode(op, request, schema, credential)
    }

    /**
     * The provider reference [element] carries, or null when it is not one.
     *
     * The shape is an object with the provider's name and an ARRAY of key names. The keys are read
     * as texts; which names are legal and how many there may be are the service's decision.
     */
    fun reference(element: JsonElement): ServiceProviderReference? {
        val entry = element as? JsonObject ?: return null
        val provider = entry.providerField("provider") ?: return null
        val names = entry["keys"] as? JsonArray ?: return null
        val keys = mutableListOf<String>()
        for (name in names) {
            keys.add((name as? JsonPrimitive)?.contentOrNull ?: return null)
        }
        return ServiceProviderReference(provider, keys)
    }

    /** Writes the `config.provider.register` fields of [request] into this document. */
    fun JsonObjectBuilder.putRegister(request: ServiceRequest.ProviderRegister) {
        put("op", JsonPrimitive(OP_REGISTER))
        put("provider", JsonPrimitive(request.provider))
        put(
            "keys",
            JsonArray(
                request.keys.map { key ->
                    buildJsonObject {
                        put("name", JsonPrimitive(key.name))
                        put("type", JsonPrimitive(key.type))
                        put("sensitivity", JsonPrimitive(key.sensitivity))
                    }
                },
            ),
        )
    }

    /** Writes the `config.provider.poll` fields of [request] into this document. */
    fun JsonObjectBuilder.putPoll(request: ServiceRequest.ProviderPoll) {
        put("op", JsonPrimitive(OP_POLL))
        put("sessionId", JsonPrimitive(request.sessionId))
        put("waitMillis", JsonPrimitive(request.waitMillis))
    }

    /** Writes the `config.provider.answer` fields of [request] into this document. */
    fun JsonObjectBuilder.putAnswer(request: ServiceRequest.ProviderAnswer) {
        put("op", JsonPrimitive(OP_ANSWER))
        put("sessionId", JsonPrimitive(request.sessionId))
        put("requestId", JsonPrimitive(request.requestId))
        put("revision", JsonPrimitive(request.revision))
        put(
            "values",
            buildJsonObject {
                request.values.forEach { (name, value) -> put(name, JsonPrimitive(value)) }
            },
        )
    }

    /** Writes the `config.provider.close` fields of [request] into this document. */
    fun JsonObjectBuilder.putClose(request: ServiceRequest.ProviderClose) {
        put("op", JsonPrimitive(OP_CLOSE))
        put("sessionId", JsonPrimitive(request.sessionId))
    }

    /**
     * The registration this line asks for.
     *
     * Only the SHAPE is decided here: a provider name, and an array of objects each one with a
     * name, a type and a sensitivity read as texts. Whether the name is legal, whether the types
     * are known and whether a key is labelled as a secret are rules, and the service refuses them
     * by name.
     */
    private fun decodeRegister(
        request: JsonObject,
        schema: String,
        credential: String?,
    ): ServiceDecoding {
        val provider = request.providerField("provider")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val entries = request["keys"] as? JsonArray
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val keys = mutableListOf<ServiceProviderKey>()
        for (entry in entries) {
            val declaration = entry as? JsonObject
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            keys.add(
                ServiceProviderKey(
                    name = declaration.text("name")
                        ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                    type = declaration.text("type")
                        ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                    sensitivity = declaration.text("sensitivity")
                        ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                ),
            )
        }
        return ServiceDecoding.Decoded(ServiceRequest.ProviderRegister(schema, provider, keys), credential)
    }

    /**
     * The poll this line asks for.
     *
     * The wait is a non-negative number of milliseconds no bigger than the protocol's bound; an
     * absent wait is a poll that does not wait. The service caps it again with its own limit.
     */
    private fun decodePoll(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val sessionId = request.providerField("sessionId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val waitMillis = if (request["waitMillis"] == null) {
            0L
        } else {
            (request["waitMillis"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        if (waitMillis < 0L || waitMillis > ServiceProtocol.MAX_PROVIDER_POLL_WAIT_MILLIS) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        return ServiceDecoding.Decoded(ServiceRequest.ProviderPoll(schema, sessionId, waitMillis), credential)
    }

    /**
     * The answer this line carries.
     *
     * The values have the shape of the configuration's: an OBJECT whose entries are all PRIMITIVES,
     * each read as its text. The type of each value is checked by the service against the type the
     * provider declared.
     */
    private fun decodeAnswer(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val sessionId = request.providerField("sessionId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val requestId = request.providerField("requestId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val revision = request.providerField("revision")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val entries = request["values"] as? JsonObject
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val values = LinkedHashMap<String, String>()
        for ((name, value) in entries) {
            values[name] = (value as? JsonPrimitive)?.contentOrNull
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        return ServiceDecoding.Decoded(
            ServiceRequest.ProviderAnswer(schema, sessionId, requestId, revision, values),
            credential,
        )
    }

    /**
     * The label [key] holds, or null when it holds none, is empty or is longer than the bound.
     *
     * Used for the names, the ids and the revision of the provider requests: they are keys of the
     * registry and never paths, and what a legal one looks like is the service's decision.
     */
    private fun JsonObject.providerField(key: String): String? {
        val value = text(key) ?: return null
        if (value.isEmpty() || value.length > ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH) return null
        return value
    }
}
