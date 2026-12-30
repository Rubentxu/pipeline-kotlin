package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * The reading and writing of a request to START a run, and of the description of its parameters.
 *
 * Only this tramo is decided here: the script and workspace names within their bounds, the
 * idempotency key within its bound, the configuration and the parameter values as objects of
 * primitives read as texts, the declaration the caller knows, the providers the start names, the
 * stash imports and the names declared sensitive. Whether a script is admitted, whether a value
 * fits the declaration and whether a named provider session is alive are rules, and the service
 * refuses them by name. The verb that opens the line is still dispatched by [ServiceCodec]: this
 * reader receives a line whose operation is already known and returns the decision — the start
 * it asks for, or its refusal — and the caller performs the effect.
 */
internal object StartRequestReader {

    /**
     * The start request this line asks for.
     *
     * ## The script is read BEFORE anything else of the request
     *
     * Because a request without a script is not a request: the script is
     * what the client asks to run, and a line that does not name it names
     * nothing to start.
     *
     * ## Why the names are bounded here and not later
     *
     * Because the bound is about the LINE, and the line is what arrives.
     * A name of a megabyte is refused before it reaches the service's
     * admission, which is the same rule the run id follows.
     *
     * ## Why the workspace and the key may be absent
     *
     * Because both are optional in the CONTRACT: a run without a workspace
     * runs in the product's own scratch, and a request without a key is a
     * request that does not ask to be repeatable. An absent field is not a
     * malformed field; a field of the wrong SHAPE is.
     */
    fun decodeStartRun(request: JsonObject, schema: String, credential: String?): ServiceDecoding {
        val script = request.text("script") ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        if (script.isEmpty() || script.length > ServiceProtocol.MAX_SCRIPT_NAME_LENGTH) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        val workspace = request.text("workspace")
        if (workspace != null && (workspace.isEmpty() || workspace.length > ServiceProtocol.MAX_WORKSPACE_NAME_LENGTH)) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        val key = request.text("idempotencyKey")
        if (key != null && (key.isEmpty() || key.length > ServiceProtocol.MAX_IDEMPOTENCY_KEY_LENGTH)) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        val configuration = request.configuration()
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val parameters = request.parameters()
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val parameterContract = request.parameterContract()
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val providerElement = request["configurationProvider"]
        val configurationProvider = if (providerElement == null) {
            null
        } else {
            ProviderSessionCodec.reference(providerElement)
                ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        val credentialProvider = when (val named = CredentialProviderWire.startProvider(request)) {
            CredentialProviderWire.Named.Absent -> null
            CredentialProviderWire.Named.Malformed -> return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            is CredentialProviderWire.Named.Present -> named.name
        }
        val toolProvider = when (val named = ToolProviderWire.startProvider(request)) {
            ToolProviderWire.Named.Absent -> null
            ToolProviderWire.Named.Malformed -> return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
            is ToolProviderWire.Named.Present -> named.name
        }
        val stashes = StashImportWire.decode(request)
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        val sensitiveParameters = SensitiveParameterWire.decode(request)
            ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        return ServiceDecoding.Decoded(
            ServiceRequest.StartRun(
                schema = schema,
                script = script,
                workspace = workspace,
                idempotencyKey = key,
                configuration = configuration,
                parameters = parameters,
                parameterContract = parameterContract,
                configurationProvider = configurationProvider,
                credentialProvider = credentialProvider,
                stashes = stashes,
                toolProvider = toolProvider,
                sensitiveParameters = sensitiveParameters,
            ),
            credential,
        )
    }

    /**
     * The description this line asks for.
     *
     * The script is read with the same rule the start reads it with: the name is bounded and it
     * is not blank, because a request about no script is not a request.
     */
    fun decodeDescribeParameters(
        request: JsonObject,
        schema: String,
        credential: String?,
    ): ServiceDecoding {
        val script = request.text("script") ?: return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        if (script.isEmpty() || script.length > ServiceProtocol.MAX_SCRIPT_NAME_LENGTH) {
            return ServiceDecoding.Refused(ServiceRefusal.MalformedRequest)
        }
        return ServiceDecoding.Decoded(
            ServiceRequest.DescribeParameters(schema, script),
            credential,
        )
    }

    /** Writes the `run.start` fields of [request] into this document. */
    fun JsonObjectBuilder.putStartRun(request: ServiceRequest.StartRun) {
        put("op", JsonPrimitive("run.start"))
        put("script", JsonPrimitive(request.script))
        request.workspace?.let { put("workspace", JsonPrimitive(it)) }
        request.idempotencyKey?.let { put("idempotencyKey", JsonPrimitive(it)) }
        if (request.configuration.isNotEmpty()) {
            put(
                "configuration",
                buildJsonObject {
                    request.configuration.forEach { (name, value) ->
                        put(name, JsonPrimitive(value))
                    }
                },
            )
        }
        if (request.parameters.isNotEmpty()) {
            put(
                "parameters",
                buildJsonObject {
                    request.parameters.forEach { (name, value) ->
                        put(name, JsonPrimitive(value))
                    }
                },
            )
        }
        request.configurationProvider?.let { reference ->
            put(
                "configurationProvider",
                buildJsonObject {
                    put("provider", JsonPrimitive(reference.provider))
                    put("keys", JsonArray(reference.keys.map { JsonPrimitive(it) }))
                },
            )
        }
        request.credentialProvider?.let { put("credentialProvider", JsonPrimitive(it)) }
        request.toolProvider?.let { put("toolProvider", JsonPrimitive(it)) }
        if (request.stashes.isNotEmpty()) {
            put("stashes", JsonArray(request.stashes.map { JsonPrimitive(it) }))
        }
        if (request.sensitiveParameters.isNotEmpty()) {
            put("sensitiveParameters", JsonArray(request.sensitiveParameters.map { JsonPrimitive(it) }))
        }
        if (request.parameterContract.isNotEmpty()) {
            put("parameterContract", ServiceCodec.encodeParameterContract(request.parameterContract))
        }
    }

    /**
     * The parameters this line carries, or null when it carries a shape the protocol does not
     * admit.
     *
     * The shape is the one of the configuration: an OBJECT whose entries are all PRIMITIVES, and
     * a value is read as its text. What the values may BE is not decided here: the rules of the
     * parameters are the service's decision, and the service refuses them by name.
     */
    private fun JsonObject.parameters(): Map<String, String>? {
        val element = this["parameters"] ?: return emptyMap()
        val entries = element as? JsonObject ?: return null
        val values = LinkedHashMap<String, String>()
        for ((name, value) in entries) {
            val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
            values[name] = text
        }
        return values
    }

    /** The `stashes` field of `run.start` as the line carries it. */
    private object StashImportWire {

        /**
         * The stash import names [request] carries, or null when it carries a shape the protocol
         * does not admit: an ARRAY of non-empty texts, each no longer than a workspace name, at
         * most [ServiceProtocol.MAX_STASH_IMPORTS] of them. Whether a name resolves is the
         * service's decision, and the service refuses it by name.
         */
        fun decode(request: JsonObject): List<String>? {
            val element = request["stashes"] ?: return emptyList()
            val entries = element as? JsonArray ?: return null
            if (entries.size > ServiceProtocol.MAX_STASH_IMPORTS) return null
            return entries.map { entry ->
                val name = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                if (name.isEmpty() || name.length > ServiceProtocol.MAX_WORKSPACE_NAME_LENGTH) return null
                name
            }
        }
    }

    /** The `sensitiveParameters` field of `run.start` as the line carries it. */
    private object SensitiveParameterWire {

        /**
         * The parameter names [request] declares sensitive, or null when it carries a shape the
         * protocol does not admit: an ARRAY of non-empty texts, each no longer than
         * [ServiceProtocol.MAX_SENSITIVE_PARAMETER_NAME_LENGTH], at most
         * [ServiceProtocol.MAX_SENSITIVE_PARAMETERS] of them. An ABSENT field is the empty
         * declaration, which is the request that always was. Whether a name is one the
         * declaration knows, and whether the value it names was delivered, are the service's
         * decision: this reader decides the SHAPE of the line and nothing else.
         *
         * ## Why a shape the protocol does not admit is malformed here and not refused later
         *
         * Because a declaration that cannot be read as names protects nothing, and a start
         * that proceeds under it would persist in clear the very values the client came to
         * protect. Refusing the line is the fail-closed answer: the client fixes the shape
         * and repeats, and no value is written anywhere.
         */
        fun decode(request: JsonObject): List<String>? {
            val element = request["sensitiveParameters"] ?: return emptyList()
            val entries = element as? JsonArray ?: return null
            if (entries.size > ServiceProtocol.MAX_SENSITIVE_PARAMETERS) return null
            return entries.map { entry ->
                val name = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                if (name.isEmpty() || name.length > ServiceProtocol.MAX_SENSITIVE_PARAMETER_NAME_LENGTH) return null
                name
            }
        }
    }

    /**
     * The declaration this line carries, or null when it carries a shape the protocol does not
     * admit.
     *
     * ## What the shape is
     *
     * An ARRAY of objects, each one a parameter: a name, a type, an optional default, an optional
     * set of choices, and the obligation and description this build adds. The reading is the
     * ADAPTER [ParameterContractCodec.decodeParameterContract] documents: the first version of the wire is
     * read as the declaration it names, and a field the shape does not name is a shape the
     * protocol does not admit.
     *
     * ## What is NOT decided here
     *
     * Whether the declaration is one the product can check a value against. That is a RULE, and
     * the rules are the service's decision: it refuses them by name — `parameters-refused` —
     * and not here.
     */
    private fun JsonObject.parameterContract(): List<ParameterSpec>? {
        val element = this["parameterContract"] ?: return emptyList()
        return ParameterContractCodec.decodeParameterContract(element)
    }

    /**
     * The configuration this line carries, or null when it carries a shape the
     * protocol does not admit.
     *
     * ## What the shape is
     *
     * An OBJECT whose entries are all PRIMITIVES. The value of an entry is read
     * as its text, exactly as every other field of the wire is read: a number
     * is the text of that number and a boolean is the text of that boolean. That
     * is the house reading of a primitive and it is not a special case of the
     * configuration.
     *
     * ## What is refused
     *
     * A field that is not an object, and an entry whose value is not a
     * primitive. Both are a property of the LINE, and the codec is the owner of
     * the shape of a line: `malformed-request` is the word for it.
     *
     * ## What the RULES are NOT
     *
     * The count of the entries, the shape of a name, the length of a value and
     * the names that are refused are the service's decision, and the service
     * refuses them by name — `run-configuration-refused` — and not here. The
     * difference matters: a rule is a DECISION, and a decision the service does
     * not take is not taken by the codec either.
     */
    private fun JsonObject.configuration(): Map<String, String>? {
        val element = this["configuration"] ?: return emptyMap()
        val entries = element as? JsonObject ?: return null
        val values = LinkedHashMap<String, String>()
        for ((name, value) in entries) {
            val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
            values[name] = text
        }
        return values
    }
}
