package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * The decoding and encoding of the operations of a tool provider session.
 *
 * Only the SHAPE of a line is decided here: a name, an id, a decision of exactly two words, a
 * descriptor whose fields are texts within their bounds and a denial in the closed vocabulary
 * of [ServiceToolDenial]. Whether the name is legal, whether the session is alive and whether
 * the descriptor satisfies the requirement that was asked are rules, and the service refuses
 * them by name.
 *
 * One reading and one writing per operation of a session, plus the readers they share: the
 * function count is the size of this session's contract.
 */
@Suppress("TooManyFunctions")
internal object ToolProviderWire {

    private const val OP_REGISTER = "tool.provider.register"
    private const val OP_POLL = "tool.provider.poll"
    private const val OP_ANSWER = "tool.provider.answer"
    private const val OP_RENEW = "tool.provider.renew"
    private const val OP_CLOSE = "tool.provider.close"

    private const val DECISION_GRANT = "grant"
    private const val DECISION_DENY = "deny"

    private const val DENIAL_NOT_INSTALLED = "not-installed"
    private const val DENIAL_VERSION_MISMATCH = "version-mismatch"
    private const val DENIAL_DIGEST_MISMATCH = "digest-mismatch"
    private const val DENIAL_INVALID_DESCRIPTOR = "invalid-descriptor"
    private const val DENIAL_UNAVAILABLE = "unavailable"

    /** A word an unavailable denial may carry: lowercase words joined by hyphens, never a sentence. */
    private val UNAVAILABLE_WORD = Regex("[a-z][a-z0-9-]{0,63}")

    /**
     * Decodes the operations of a tool provider session, delegating to the credential provider
     * wire when [op] is none of them.
     */
    fun decode(op: String, request: JsonObject, schema: String, credential: String?): ServiceDecoding =
        when (op) {
            OP_REGISTER -> {
                val provider = request.label("provider")
                if (provider == null) {
                    ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
                } else {
                    ServiceDecoding.Decoded(ServiceRequest.ToolRegister(schema, provider), credential)
                }
            }
            OP_POLL -> decodePoll(request, schema, credential)
            OP_ANSWER -> decodeAnswer(request, schema, credential)
            OP_RENEW -> decodeRenew(request, schema, credential)
            OP_CLOSE -> {
                val sessionId = request.label("sessionId")
                if (sessionId == null) {
                    ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
                } else {
                    ServiceDecoding.Decoded(ServiceRequest.ToolClose(schema, sessionId), credential)
                }
            }
            else -> CredentialProviderWire.decode(op, request, schema, credential)
        }

    /**
     * The name of the provider a start names, or null when the field is absent.
     *
     * A field that is present and is not a name is reported by [Named.Malformed] and not read as
     * absent: a start that asked for a controller and named it badly must not run with the
     * machine's own installations.
     */
    fun startProvider(request: JsonObject): Named {
        val element = request["toolProvider"] ?: return Named.Absent
        val name = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (name.isNullOrEmpty() || name.length > ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH) return Named.Malformed
        return Named.Present(name)
    }

    /** What the `toolProvider` field of a start came to. */
    sealed interface Named {
        /** The start names no provider. */
        data object Absent : Named

        /** The start names the provider [name]. */
        data class Present(val name: String) : Named

        /** The field is there and is not a name. */
        data object Malformed : Named
    }

    /** Writes the `tool.provider.register` fields of [request] into this document. */
    fun JsonObjectBuilder.putRegister(request: ServiceRequest.ToolRegister) {
        put("op", JsonPrimitive(OP_REGISTER))
        put("provider", JsonPrimitive(request.provider))
    }

    /** Writes the `tool.provider.poll` fields of [request] into this document. */
    fun JsonObjectBuilder.putPoll(request: ServiceRequest.ToolPoll) {
        put("op", JsonPrimitive(OP_POLL))
        put("sessionId", JsonPrimitive(request.sessionId))
        put("waitMillis", JsonPrimitive(request.waitMillis))
    }

    /** Writes the `tool.provider.answer` fields of [request] into this document. */
    fun JsonObjectBuilder.putAnswer(request: ServiceRequest.ToolAnswer) {
        put("op", JsonPrimitive(OP_ANSWER))
        put("sessionId", JsonPrimitive(request.sessionId))
        put("requestId", JsonPrimitive(request.requestId))
        put("decision", JsonPrimitive(if (request.granted) DECISION_GRANT else DECISION_DENY))
        if (request.granted) {
            request.revision?.let { put("revision", JsonPrimitive(it)) }
            request.descriptor?.let { descriptor ->
                put(
                    "descriptor",
                    buildJsonObject {
                        put("name", JsonPrimitive(descriptor.name))
                        put("version", JsonPrimitive(descriptor.version))
                        put("digest", JsonPrimitive(descriptor.digest))
                        put("root", JsonPrimitive(descriptor.root))
                        put("binDirectories", JsonArray(descriptor.binDirectories.map { JsonPrimitive(it) }))
                        put(
                            "exports",
                            buildJsonObject {
                                descriptor.exports.forEach { (name, value) -> put(name, JsonPrimitive(value)) }
                            },
                        )
                    },
                )
            }
        } else {
            request.denial?.let { denial ->
                put(
                    "denial",
                    buildJsonObject {
                        put("reason", JsonPrimitive(denial.word))
                        when (denial) {
                            is ServiceToolDenial.VersionMismatch ->
                                put("installedVersion", JsonPrimitive(denial.installedVersion))

                            is ServiceToolDenial.DigestMismatch ->
                                put("actualDigest", JsonPrimitive(denial.actualDigest))

                            is ServiceToolDenial.Unavailable ->
                                put("unavailableReason", JsonPrimitive(denial.reason))

                            ServiceToolDenial.NotInstalled, ServiceToolDenial.InvalidDescriptor -> Unit
                        }
                    },
                )
            }
        }
    }

    /**
     * Writes the `tool.provider.renew` fields of [request] into this document.
     *
     * An absent extension asks for the slice the service grants by default, so a renewal that
     * asks for none writes none — as a poll without a wait writes no wait.
     */
    fun JsonObjectBuilder.putRenew(request: ServiceRequest.ToolRenew) {
        put("op", JsonPrimitive(OP_RENEW))
        put("sessionId", JsonPrimitive(request.sessionId))
        put("requestId", JsonPrimitive(request.requestId))
        if (request.extendMillis > 0L) {
            put("extendMillis", JsonPrimitive(request.extendMillis))
        }
    }

    /** Writes the `tool.provider.close` fields of [request] into this document. */
    fun JsonObjectBuilder.putClose(request: ServiceRequest.ToolClose) {
        put("op", JsonPrimitive(OP_CLOSE))
        put("sessionId", JsonPrimitive(request.sessionId))
    }

    /**
     * The poll this line asks for.
     *
     * The wait is a non-negative number of milliseconds no bigger than the protocol's bound; an
     * absent wait is a poll that does not wait. The service caps it again with its own limit.
     */
    private fun decodePoll(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val sessionId = request.label("sessionId")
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
        return ServiceDecoding.Decoded(ServiceRequest.ToolPoll(schema, sessionId, waitMillis), credential)
    }

    /**
     * The answer this line carries.
     *
     * The decision is one of two words. A grant carries a revision and a descriptor; a denial
     * carries a denial and nothing else, because a line that hands a release over and refuses
     * at the same time is not a decision to be interpreted.
     */
    private fun decodeAnswer(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val sessionId = request.label("sessionId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val requestId = request.label("requestId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val granted = when (request.string("decision")) {
            DECISION_GRANT -> true
            DECISION_DENY -> false
            else -> return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        if (granted) {
            if (request.containsKey("denial")) return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            val revision = request.label("revision")
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            val descriptor = decodeDescriptor(request["descriptor"])
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            return ServiceDecoding.Decoded(
                ServiceRequest.ToolAnswer(schema, sessionId, requestId, granted, revision, descriptor, null),
                credential,
            )
        }
        if (request.containsKey("descriptor") || request.containsKey("revision")) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        val denial = decodeDenial(request["denial"])
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        return ServiceDecoding.Decoded(
            ServiceRequest.ToolAnswer(schema, sessionId, requestId, granted, null, null, denial),
            credential,
        )
    }

    /**
     * The renewal this line asks for.
     *
     * The extension is a positive number of milliseconds no bigger than the protocol's bound;
     * an absent extension asks for the slice the service grants by default. The service caps
     * the slice again with its own limit.
     */
    private fun decodeRenew(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val sessionId = request.label("sessionId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val requestId = request.label("requestId")
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val extendMillis = if (request["extendMillis"] == null) {
            0L
        } else {
            (request["extendMillis"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        if (request["extendMillis"] != null &&
            (extendMillis < 1L || extendMillis > ServiceProtocol.MAX_PROVIDER_RENEW_MILLIS)
        ) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        return ServiceDecoding.Decoded(ServiceRequest.ToolRenew(schema, sessionId, requestId, extendMillis), credential)
    }

    /**
     * The descriptor [element] carries, or null when it is not one.
     *
     * Only the shape is decided here: texts within their bounds, an array of directory texts
     * and an object of export texts. Whether the release satisfies the requirement, and
     * whether the places it names are inside its root, are rules, and the service refuses
     * them by name.
     */
    internal fun decodeDescriptor(element: kotlinx.serialization.json.JsonElement?): ServiceToolDescriptor? {
        val entry = element as? JsonObject ?: return null
        val name = entry.label("name") ?: return null
        val version = entry.label("version") ?: return null
        val digest = entry.label("digest") ?: return null
        val root = entry.label("root", ServiceProtocol.MAX_TOOL_PATH_LENGTH) ?: return null
        val binElement = entry["binDirectories"] as? JsonArray ?: return null
        if (binElement.size > ServiceProtocol.MAX_TOOL_DIRECTORIES) return null
        val binDirectories = mutableListOf<String>()
        for (directory in binElement) {
            val text = (directory as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (text.isEmpty() || text.length > ServiceProtocol.MAX_TOOL_PATH_LENGTH) return null
            binDirectories.add(text)
        }
        val exportsElement = entry["exports"] as? JsonObject ?: return null
        if (exportsElement.size > ServiceProtocol.MAX_TOOL_EXPORTS) return null
        val exports = LinkedHashMap<String, String>()
        for ((variable, value) in exportsElement) {
            if (variable.isEmpty() || variable.length > ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH) return null
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (text.isEmpty() || text.length > ServiceProtocol.MAX_TOOL_PATH_LENGTH) return null
            exports[variable] = text
        }
        return ServiceToolDescriptor(name, version, digest, root, binDirectories, exports)
    }

    /** The denial [element] carries, or null when it is not one of the closed words. */
    internal fun decodeDenial(element: kotlinx.serialization.json.JsonElement?): ServiceToolDenial? {
        val entry = element as? JsonObject ?: return null
        return when (entry.string("reason")) {
            DENIAL_NOT_INSTALLED -> ServiceToolDenial.NotInstalled
            DENIAL_INVALID_DESCRIPTOR -> ServiceToolDenial.InvalidDescriptor
            DENIAL_VERSION_MISMATCH -> ServiceToolDenial.VersionMismatch(
                entry.label("installedVersion") ?: return null,
            )
            DENIAL_DIGEST_MISMATCH -> ServiceToolDenial.DigestMismatch(
                entry.label("actualDigest") ?: return null,
            )
            DENIAL_UNAVAILABLE -> {
                val reason = entry.string("unavailableReason") ?: return null
                if (!UNAVAILABLE_WORD.matches(reason)) return null
                ServiceToolDenial.Unavailable(reason)
            }
            else -> null
        }
    }

    /** The label [key] holds as a string, or null when it holds none, is empty or is over the bound. */
    private fun JsonObject.label(key: String, maxLength: Int = ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH): String? {
        val value = string(key) ?: return null
        if (value.isEmpty() || value.length > maxLength) return null
        return value
    }

    /** The text [key] holds when it is a JSON string, and null for anything else, a number included. */
    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
