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
 * ok:false, refusal}` where the refusal is one of the fixed words of this contract and carries
 * the facts its case decides by: the requirement it was asked for, and each field the case
 * names. A release is asked for with `{schema, token, op:"release", idempotencyKey}` and
 * answered with `{schema, ok:true, released}`.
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

    /**
     * The request line asking for [requirement] under [idempotencyKey] at acquisition ordinal
     * [acquisitionOrdinal].
     *
     * The ordinal travels twice: as `attempt`, the word lines written before it had its own
     * name carried, and as `acquisitionOrdinal`, which says what the number counts. It is the
     * ordinal of the acquisition within the run, never the attempt of an execution.
     */
    fun encodeAcquire(token: String, idempotencyKey: String, acquisitionOrdinal: Long, requirement: ToolRequirement): String =
        buildJsonObject {
            put("schema", SCHEMA)
            put("token", token)
            put("op", OPERATION_ACQUIRE)
            put("idempotencyKey", idempotencyKey)
            put("attempt", acquisitionOrdinal)
            put("acquisitionOrdinal", acquisitionOrdinal)
            put("requirement", requirementJson(requirement))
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
                is ToolRefusal.NotInstalled -> {
                    put("refusal", "not-installed")
                    put("requirement", requirementJson(refusal.requirement))
                }

                is ToolRefusal.VersionMismatch -> {
                    put("refusal", "version-mismatch")
                    put("requirement", requirementJson(refusal.requirement))
                    put("installedVersion", refusal.installedVersion)
                }

                is ToolRefusal.DigestMismatch -> {
                    put("refusal", "digest-mismatch")
                    put("requirement", requirementJson(refusal.requirement))
                    put("expectedDigest", refusal.expected.value)
                    put("actualDigest", refusal.actual.value)
                }

                is ToolRefusal.InvalidDescriptor -> {
                    put("refusal", "invalid-descriptor")
                    put("requirement", requirementJson(refusal.requirement))
                    put("detail", refusal.detail)
                }

                ToolRefusal.Unconfigured -> put("refusal", "unconfigured")
                is ToolRefusal.Unavailable -> {
                    put("refusal", "unavailable")
                    put("reason", refusal.reason)
                }

                is ToolRefusal.DuplicateTool -> {
                    put("refusal", "duplicate-tool")
                    put("name", refusal.name)
                }

                is ToolRefusal.ConflictingExports -> {
                    put("refusal", "conflicting-exports")
                    put("variable", refusal.variable)
                    put("firstTool", refusal.firstTool)
                    put("secondTool", refusal.secondTool)
                }

                is ToolRefusal.ReservedExport -> {
                    put("refusal", "reserved-export")
                    put("variable", refusal.variable)
                    put("tool", refusal.tool)
                }

                is ToolRefusal.CatalogueInvalid -> {
                    put("refusal", "catalogue-invalid")
                    put("detail", refusal.detail)
                }

                is ToolRefusal.IncompatiblePlatform -> {
                    put("refusal", "incompatible-platform")
                    put("requirement", requirementJson(refusal.requirement))
                    put("requiredPlatform", refusal.required)
                    put("actualPlatform", refusal.actual)
                }

                is ToolRefusal.BackendNotAllowed -> {
                    put("refusal", "backend-not-allowed")
                    put("requirement", requirementJson(refusal.requirement))
                    put("backend", refusal.backend)
                }

                is ToolRefusal.SourceNotApproved -> {
                    put("refusal", "source-not-approved")
                    put("requirement", requirementJson(refusal.requirement))
                    put("source", refusal.source)
                }

                is ToolRefusal.InstallerUnavailable -> {
                    put("refusal", "installer-unavailable")
                    put("detail", refusal.detail)
                }

                is ToolRefusal.InstallationFailed -> {
                    put("refusal", "installation-failed")
                    put("requirement", requirementJson(refusal.requirement))
                    put("detail", refusal.detail)
                }

                is ToolRefusal.InstallationTimedOut -> {
                    put("refusal", "installation-timed-out")
                    put("requirement", requirementJson(refusal.requirement))
                    put("timeoutSeconds", refusal.timeoutSeconds)
                }

                is ToolRefusal.InstallationCancelled -> {
                    put("refusal", "installation-cancelled")
                    put("requirement", requirementJson(refusal.requirement))
                }

                is ToolRefusal.OfflineUnavailable -> {
                    put("refusal", "offline-unavailable")
                    put("requirement", requirementJson(refusal.requirement))
                }

                is ToolRefusal.ContentMismatch -> {
                    put("refusal", "content-mismatch")
                    put("requirement", requirementJson(refusal.requirement))
                    put("expectedDigest", refusal.expected.value)
                    put("actualDigest", refusal.actual.value)
                }

                is ToolRefusal.NotRelocatable -> {
                    put("refusal", "not-relocatable")
                    put("requirement", requirementJson(refusal.requirement))
                    put("detail", refusal.detail)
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
                // A line that names the ordinal twice must name the same number twice.
                val ordinal = fields["acquisitionOrdinal"]?.let { element ->
                    (element as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                        ?: return RequestReading.Unreadable
                }
                if (ordinal != null && ordinal != attempt) return RequestReading.Unreadable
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
        if (!ok) return readRefused(fields)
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

    /**
     * The refusal [fields] carry, or unreadable when the word is not of this contract or a
     * case is missing a fact its word promises.
     */
    private fun readRefused(fields: JsonObject): ResponseReading {
        val word = textOf(fields, "refusal") ?: return ResponseReading.Unreadable
        val refused = refusedFrom(fields, word)
        return if (isReadableRefusal(refused)) refused else ResponseReading.Unreadable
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

    /** A request as the tool broker reads it. The token is never printed. */
    sealed interface Request {

        /**
         * Asks for [requirement] under [idempotencyKey] at acquisition ordinal [attempt].
         *
         * [attempt] is a legacy name kept so lines written before the ordinal had its own name
         * still read; [acquisitionOrdinal] is the same number under the name that says what it
         * counts, and a mismatch between the two words is not a request.
         */
        data class Acquire(
            val token: String,
            val idempotencyKey: String,
            val attempt: Long,
            val requirement: ToolRequirement,
        ) : Request {

            /** The ordinal of this acquisition within its run, under its own name. */
            val acquisitionOrdinal: Long get() = attempt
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

        /**
         * The broker said why nothing is handed out, in a fixed word and its deciding facts.
         *
         * Only the facts the word names are present; a fact a line never wrote reads as null,
         * so a line written before a fact existed reads exactly as it did then.
         */
        data class Refused(
            val word: String,
            val installedVersion: String?,
            val actualDigest: String?,
            val reason: String?,
            val requirement: ToolRequirement? = null,
            val detail: String? = null,
            val expectedDigest: String? = null,
            val requiredPlatform: String? = null,
            val actualPlatform: String? = null,
            val backend: String? = null,
            val source: String? = null,
            val timeoutSeconds: Long? = null,
            val name: String? = null,
            val variable: String? = null,
            val firstTool: String? = null,
            val secondTool: String? = null,
            val tool: String? = null,
        ) : ResponseReading

        /** The line was not an answer of this contract. */
        data object Unreadable : ResponseReading
    }
}

/**
 * The refusal words whose lines predate carrying every fact, with the broker words.
 *
 * A fact such a line never wrote reads as absent, exactly as it did, and its reader
 * supplies the fallback: these words are readable with whatever facts the line holds.
 */
private val LENIENT_REFUSAL_WORDS: Set<String> = setOf(
    "not-installed", "version-mismatch", "digest-mismatch", "invalid-descriptor",
    "unconfigured", "unavailable",
    ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE,
    ToolBrokerWire.REFUSAL_SESSION_NOT_RECOGNIZED,
    ToolBrokerWire.REFUSAL_BROKER_FAILED,
)

/** The refusal words that promise only a detail. */
private val DETAIL_ONLY_REFUSAL_WORDS: Set<String> = setOf("catalogue-invalid", "installer-unavailable")

/** The refusal words that promise only the requirement they were asked for. */
private val REQUIREMENT_ONLY_REFUSAL_WORDS: Set<String> = setOf("installation-cancelled", "offline-unavailable")

/** The refusal words that promise the requirement and a detail. */
private val REQUIREMENT_DETAIL_REFUSAL_WORDS: Set<String> = setOf("installation-failed", "not-relocatable")

/**
 * Whether [refused] carries every fact its word promises.
 *
 * A word nobody writes yet is not a refusal of this contract, so it is not readable
 * rather than read as a case it does not name.
 */
private fun isReadableRefusal(refused: ToolBrokerWire.ResponseReading.Refused): Boolean = when {
    refused.word in LENIENT_REFUSAL_WORDS -> true
    refused.word in DETAIL_ONLY_REFUSAL_WORDS -> refused.detail != null
    refused.word in REQUIREMENT_ONLY_REFUSAL_WORDS -> refused.requirement != null
    refused.word in REQUIREMENT_DETAIL_REFUSAL_WORDS ->
        refused.requirement != null && refused.detail != null

    else -> isReadableStrictRefusal(refused)
}

/** Whether a refusal with several deciding facts carries each of them. */
private fun isReadableStrictRefusal(refused: ToolBrokerWire.ResponseReading.Refused): Boolean =
    when (refused.word) {
        "duplicate-tool" -> refused.name != null
        "conflicting-exports" ->
            refused.variable != null && refused.firstTool != null && refused.secondTool != null

        "reserved-export" -> refused.variable != null && refused.tool != null
        "incompatible-platform" ->
            refused.requirement != null && refused.requiredPlatform != null && refused.actualPlatform != null

        "backend-not-allowed" -> refused.requirement != null && refused.backend != null
        "source-not-approved" -> refused.requirement != null && refused.source != null
        "installation-timed-out" -> refused.requirement != null && refused.timeoutSeconds != null
        "content-mismatch" ->
            refused.requirement != null && isDigestText(refused.expectedDigest) &&
                isDigestText(refused.actualDigest)

        else -> false
    }

/** The refusal [fields] carry under [word], with each fact the line holds or null. */
private fun refusedFrom(fields: JsonObject, word: String): ToolBrokerWire.ResponseReading.Refused =
    ToolBrokerWire.ResponseReading.Refused(
        word = word,
        installedVersion = labelOf(fields, "installedVersion"),
        actualDigest = labelOf(fields, "actualDigest", ServiceProtocol.MAX_TOOL_PATH_LENGTH),
        reason = labelOf(fields, "reason"),
        requirement = ToolBrokerWire.decodeRequirement(fields["requirement"]),
        detail = labelOf(fields, "detail", ServiceProtocol.MAX_TOOL_PATH_LENGTH),
        expectedDigest = labelOf(fields, "expectedDigest", ServiceProtocol.MAX_TOOL_PATH_LENGTH),
        requiredPlatform = labelOf(fields, "requiredPlatform"),
        actualPlatform = labelOf(fields, "actualPlatform"),
        backend = labelOf(fields, "backend"),
        source = labelOf(fields, "source", ServiceProtocol.MAX_TOOL_PATH_LENGTH),
        timeoutSeconds = (fields["timeoutSeconds"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.contentOrNull?.toLongOrNull(),
        name = labelOf(fields, "name"),
        variable = labelOf(fields, "variable"),
        firstTool = labelOf(fields, "firstTool"),
        secondTool = labelOf(fields, "secondTool"),
        tool = labelOf(fields, "tool"),
    )

/** Whether [text] is a digest a reader may hand on: present and not blank. */
private fun isDigestText(text: String?): Boolean =
    try {
        text?.let { Digest(it) } != null
    } catch (_: IllegalArgumentException) {
        false
    }

/** The JSON object [requirement] travels as, in a request and in a refusal alike. */
private fun requirementJson(requirement: ToolRequirement): JsonObject = buildJsonObject {
    put("name", requirement.name)
    put("version", requirement.version)
    requirement.digest?.let { put("digest", it.value) }
}

/** The JSON object [line] holds, or null when it holds anything else. */
private fun objectOf(line: String): JsonObject? =
    try {
        Json.parseToJsonElement(line) as? JsonObject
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
