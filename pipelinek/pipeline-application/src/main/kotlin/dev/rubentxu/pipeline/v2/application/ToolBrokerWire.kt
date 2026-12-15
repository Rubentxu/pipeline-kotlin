package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.service.ServiceProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The contract `pipelinek.toolbroker/1`: what a run and its tool broker say to each other over
 * a private socket.
 *
 * ## The shape
 *
 * One request per connection, one line each way. The run sends `{schema, token, op:"acquire",
 * idempotencyKey, attempt, requirement}` and the broker answers `{schema, ok:true, revision,
 * descriptor}` — the descriptor of a release already installed on this machine — or `{schema,
 * ok:false, refusal}` where the refusal is one of the fixed words of this contract and, for
 * the two cases a remedy needs, the fact that decides it. A release is asked for with
 * `{schema, token, op:"release", idempotencyKey}` and answered with `{schema, ok:true,
 * released}`.
 *
 * ## Why the answer carries a descriptor and not a tool
 *
 * Because the release is already on this machine: what the run lacks is the verified
 * statement of where it is and of the release it is. The broker transports that statement;
 * nothing is installed, copied or fetched on the way.
 *
 * ## Reading is total and says nothing about what it read
 *
 * Both decoders accept ONLY a line of this contract and answer [RequestReading.Unreadable] /
 * [ResponseReading.Unreadable] for anything else. They never throw and they never keep a
 * fragment of the input in a reason.
 */
internal object ToolBrokerWire {

    /** The contract this wire speaks. */
    const val SCHEMA: String = "pipelinek.toolbroker/1"

    /** The operation that asks for a release. */
    const val OPERATION_ACQUIRE: String = "acquire"

    /** The operation that releases a held acquisition. */
    const val OPERATION_RELEASE: String = "release"

    /** The longest request line the broker reads, in bytes. */
    const val MAX_REQUEST_LINE_BYTES: Int = 4096

    /** The longest answer line a run reads: a descriptor within its bounds, plus the envelope. */
    const val MAX_RESPONSE_LINE_BYTES: Int = 64 * 1024

    /** The word of a request that is not a request of this contract. */
    const val REFUSAL_REQUEST_NOT_READABLE: String = "request-not-readable"

    /** The word of a token that is not the token of this run. */
    const val REFUSAL_SESSION_NOT_RECOGNIZED: String = "session-not-recognized"

    /** The word of a failure inside the broker while it answered. */
    const val REFUSAL_BROKER_FAILED: String = "broker-failed"

    private val json: Json = Json

    /** The request line asking for [requirement] under [idempotencyKey] at ordinal [attempt]. */
    fun encodeAcquire(token: String, idempotencyKey: String, attempt: Long, requirement: ToolRequirement): String =
        buildJsonObject {
            put("schema", SCHEMA)
            put("token", token)
            put("op", OPERATION_ACQUIRE)
            put("idempotencyKey", idempotencyKey)
            put("attempt", attempt)
            put(
                "requirement",
                buildJsonObject {
                    put("name", requirement.name)
                    put("version", requirement.version)
                    requirement.digest?.let { put("digest", it.value) }
                },
            )
        }.toString()

    /** The request line releasing the acquisition [idempotencyKey]. */
    fun encodeRelease(token: String, idempotencyKey: String): String =
        buildJsonObject {
            put("schema", SCHEMA)
            put("token", token)
            put("op", OPERATION_RELEASE)
            put("idempotencyKey", idempotencyKey)
        }.toString()

    /** The answer line that hands out the [materialization] read from the definition at [revision]. */
    fun encodeGranted(revision: String, materialization: ToolMaterialization): String =
        buildJsonObject {
            put("schema", SCHEMA)
            put("ok", true)
            put("revision", revision)
            put(
                "descriptor",
                buildJsonObject {
                    put("name", materialization.release.name)
                    put("version", materialization.release.version)
                    put("digest", materialization.release.digest.value)
                    put("root", materialization.root)
                    put("binDirectories", JsonArray(materialization.binDirectories.map { JsonPrimitive(it) }))
                    put(
                        "exports",
                        buildJsonObject {
                            materialization.exports.forEach { (name, value) -> put(name, value) }
                        },
                    )
                },
            )
        }.toString()

    /** The answer line that releases —or does not release— the acquisition that was asked. */
    fun encodeReleased(released: Boolean): String =
        buildJsonObject {
            put("schema", SCHEMA)
            put("ok", true)
            put("released", released)
        }.toString()

    /** The answer line that refuses with the typed [refusal] the ask earned. */
    fun encodeRefused(refusal: ToolRefusal): String {
        val document = buildJsonObject {
            put("schema", SCHEMA)
            put("ok", false)
            when (refusal) {
                is ToolRefusal.NotInstalled -> put("refusal", "not-installed")
                is ToolRefusal.VersionMismatch -> {
                    put("refusal", "version-mismatch")
                    put("installedVersion", refusal.installedVersion)
                }

                is ToolRefusal.DigestMismatch -> {
                    put("refusal", "digest-mismatch")
                    put("actualDigest", refusal.actual.value)
                }

                is ToolRefusal.InvalidDescriptor -> put("refusal", "invalid-descriptor")
                ToolRefusal.Unconfigured -> put("refusal", "unconfigured")
                is ToolRefusal.Unavailable -> {
                    put("refusal", "unavailable")
                    put("reason", refusal.reason)
                }

                is ToolRefusal.DuplicateTool, is ToolRefusal.ConflictingExports, is ToolRefusal.ReservedExport -> {
                    put("refusal", "unavailable")
                    put("reason", "composition-refused")
                }
            }
        }
        return document.toString()
    }

    /** Reads [line] as a request, or as [RequestReading.Unreadable] when it is not one. */
    fun decodeRequest(line: String): RequestReading {
        val fields = objectOf(line) ?: return RequestReading.Unreadable
        if (textOf(fields, "schema") != SCHEMA) return RequestReading.Unreadable
        val token = textOf(fields, "token") ?: return RequestReading.Unreadable
        return when (textOf(fields, "op")) {
            OPERATION_ACQUIRE -> {
                val key = labelOf(fields, "idempotencyKey") ?: return RequestReading.Unreadable
                val attempt = (fields["attempt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    ?: return RequestReading.Unreadable
                if (attempt < 0L) return RequestReading.Unreadable
                val requirement = decodeRequirement(fields["requirement"]) ?: return RequestReading.Unreadable
                RequestReading.Read(Request.Acquire(token, key, attempt, requirement))
            }
            OPERATION_RELEASE -> {
                val key = labelOf(fields, "idempotencyKey") ?: return RequestReading.Unreadable
                RequestReading.Read(Request.Release(token, key))
            }

            else -> RequestReading.Unreadable
        }
    }

    /** Reads [line] as an answer, or as [ResponseReading.Unreadable] when it is not one. */
    fun decodeResponse(line: String): ResponseReading {
        val fields = objectOf(line) ?: return ResponseReading.Unreadable
        if (textOf(fields, "schema") != SCHEMA) return ResponseReading.Unreadable
        val ok = (fields["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: return ResponseReading.Unreadable
        if (!ok) {
            val word = textOf(fields, "refusal") ?: return ResponseReading.Unreadable
            return ResponseReading.Refused(
                word = word,
                installedVersion = labelOf(fields, "installedVersion"),
                actualDigest = labelOf(fields, "actualDigest", ServiceProtocol.MAX_TOOL_PATH_LENGTH),
                reason = labelOf(fields, "reason"),
            )
        }
        if ("refusal" in fields) return ResponseReading.Unreadable
        if (textOf(fields, "revision") == null && "descriptor" !in fields) {
            // A release answer: readable, and not a grant of anything.
            val released = (fields["released"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: return ResponseReading.Unreadable
            return ResponseReading.Released(released)
        }
        val revision = labelOf(fields, "revision", ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH)
            ?: return ResponseReading.Unreadable
        val materialization = decodeMaterialization(fields["descriptor"]) ?: return ResponseReading.Unreadable
        return ResponseReading.Granted(revision, materialization)
    }

    /** The requirement [element] carries, or null when it is not one this contract reads. */
    internal fun decodeRequirement(element: JsonElement?): ToolRequirement? {
        val entry = element as? JsonObject ?: return null
        val name = labelOf(entry, "name") ?: return null
        val version = labelOf(entry, "version") ?: return null
        val digestText = entry["digest"]?.let { elementDigest ->
            (elementDigest as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotEmpty() && it.length <= ServiceProtocol.MAX_TOOL_PATH_LENGTH }
                ?: return null
        }
        val digest = try {
            digestText?.let { Digest(it) }
        } catch (_: IllegalArgumentException) {
            return null
        }
        return try {
            ToolRequirement(name, version, digest)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The materialization [element] carries, or null when it is not one this contract reads. */
    internal fun decodeMaterialization(element: JsonElement?): ToolMaterialization? {
        val entry = element as? JsonObject ?: return null
        val name = labelOf(entry, "name") ?: return null
        val version = labelOf(entry, "version") ?: return null
        val digestText = labelOf(entry, "digest", ServiceProtocol.MAX_TOOL_PATH_LENGTH) ?: return null
        val root = labelOf(entry, "root", ServiceProtocol.MAX_TOOL_PATH_LENGTH) ?: return null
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
        return try {
            ToolMaterialization(
                release = ToolRelease(name, version, Digest(digestText)),
                root = root,
                binDirectories = binDirectories,
                exports = exports,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The JSON object [line] holds, or null when it holds anything else. */
    private fun objectOf(line: String): JsonObject? =
        try {
            json.parseToJsonElement(line) as? JsonObject
        } catch (_: Exception) {
            null
        }

    /** The text of the string field [name], or null when it is absent or is not a string. */
    private fun textOf(fields: JsonObject, name: String): String? {
        val element: JsonElement = fields[name] ?: return null
        val primitive = element as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    /** The label [name] holds, or null when it holds none, is empty or is over [maxLength]. */
    private fun labelOf(fields: JsonObject, name: String, maxLength: Int = ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH): String? {
        val value = textOf(fields, name) ?: return null
        if (value.isEmpty() || value.length > maxLength) return null
        return value
    }

    /** A request as the tool broker reads it. The token is never printed. */
    sealed interface Request {

        /** Asks for [requirement] under [idempotencyKey] at acquisition ordinal [attempt]. */
        data class Acquire(
            val token: String,
            val idempotencyKey: String,
            val attempt: Long,
            val requirement: ToolRequirement,
        ) : Request {
            override fun toString(): String =
                "Acquire(idempotencyKey=$idempotencyKey, attempt=$attempt, requirement=$requirement)"
        }

        /** Releases the acquisition [idempotencyKey] holds. */
        data class Release(val token: String, val idempotencyKey: String) : Request {
            override fun toString(): String = "Release(idempotencyKey=$idempotencyKey)"
        }
    }

    /** The result of reading a request line. */
    sealed interface RequestReading {

        /** The line was a request. */
        class Read(val request: Request) : RequestReading {
            override fun toString(): String = "Read($request)"
        }

        /** The line was not a request of this contract. */
        data object Unreadable : RequestReading
    }

    /** The result of reading an answer line. */
    sealed interface ResponseReading {

        /** The broker handed out the descriptor of a release, read at [revision]. */
        data class Granted(val revision: String, val materialization: ToolMaterialization) : ResponseReading

        /** The answer to a release: whether the acquisition was held and let go. */
        data class Released(val released: Boolean) : ResponseReading

        /** The broker said why nothing is handed out, in a fixed word and its deciding facts. */
        data class Refused(
            val word: String,
            val installedVersion: String?,
            val actualDigest: String?,
            val reason: String?,
        ) : ResponseReading

        /** The line was not an answer of this contract. */
        data object Unreadable : ResponseReading
    }
}
