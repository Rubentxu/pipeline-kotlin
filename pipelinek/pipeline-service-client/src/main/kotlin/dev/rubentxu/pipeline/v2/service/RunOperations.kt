package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeObservation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The operations about a run: describing its parameters, starting it, reading its configuration,
 * cancelling it and answering the questions it waits on.
 *
 * This owner concentrates the whole `RunRequest -> RunAnswer` tramo behind the facade of
 * [ServiceClient]: the client keeps the public signatures and their documentation, and the
 * reading of each answer lives here. It depends only on the [ServiceExchange] and the [schema]
 * vocabulary the requests carry —the narrowest port that already exists— and never on the whole
 * client, so a run operation cannot reach a street, a provider session or anything else the
 * facade happens to offer. The exchange owns the travelling and translates the failures next to
 * the effect; this owner narrows each answered document to the value the caller asked for, and a
 * document that cannot be read that way is [ServiceAnswer.Unreadable] here, where it was read.
 *
 * A start is sent once: the exchange makes one question on one connection, and no failure of
 * that sending is retried here as if a start were a query, because a repeated start is a second
 * run unless the idempotency key says otherwise.
 */
internal class RunOperations(
    /** The exchange every run question travels on. */
    private val exchange: ServiceExchange,
    /** The schema the run requests speak. */
    private val schema: String,
) {

    /** The state of [runId], as [ServiceClient.runState] documents it. */
    fun runState(runId: String): ServiceAnswer<RuntimeObservation> =
        exchange.ask(ServiceRequest.RunState(schema, runId)).narrow { result ->
            when (val decoded = ServiceRunState.decode(result)) {
                is ServiceRunStateDecoding.Observed -> ServiceAnswer.Answered(decoded.observation)
                is ServiceRunStateDecoding.Unreadable -> ServiceAnswer.Unreadable(decoded.reason)
            }
        }

    /**
     * Starts a run as [ServiceClient.startRun] documents it.
     *
     * The sensitive declaration is negotiated before anything sensitive is sent, and the answer is
     * compared field by field with what was sent: a difference in any of them is unreadable, and
     * its detail names the run.
     */
    @Suppress("LongParameterList")
    fun startRun(
        script: String,
        workspace: String?,
        idempotencyKey: String?,
        configuration: Map<String, String>,
        parameters: Map<String, String>,
        parameterContract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec>,
        configurationProvider: ServiceProviderReference?,
        credentialProvider: String?,
        stashes: List<String>,
        toolProvider: String?,
        sensitiveParameters: List<String>,
    ): ServiceAnswer<ServiceRunStart> {
        if (sensitiveParameters.isNotEmpty()) {
            val supported = exchange.ask(ServiceRequest.Version(schema)).narrow { result ->
                if (result.boolean("supportsSensitiveParameters") == true) {
                    ServiceAnswer.Answered(Unit)
                } else {
                    ServiceAnswer.Unreadable(
                        "the service does not declare support for sensitive parameters, " +
                            "and the start that carries their values was not sent",
                    )
                }
            }
            when (supported) {
                is ServiceAnswer.Answered -> Unit
                is ServiceAnswer.Refused -> return supported
                is ServiceAnswer.Unreachable -> return supported
                is ServiceAnswer.Unreadable -> return supported
                else -> return ServiceAnswer.TimedOut
            }
        }
        return exchange.ask(
            ServiceRequest.StartRun(
                schema = schema,
                script = script,
                workspace = workspace,
                idempotencyKey = idempotencyKey,
                configuration = configuration,
                parameters = parameters,
                parameterContract = parameterContract,
                configurationProvider = configurationProvider,
                credentialProvider = credentialProvider,
                stashes = stashes,
                toolProvider = toolProvider,
            ).withSensitiveParameters(sensitiveParameters),
        ).narrow { result ->
            val runId = result.string("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val correlationId = result.string("correlationId")
                ?: return@narrow ServiceAnswer.Unreadable("no correlationId")
            val ownerId = result.string("ownerId")
                ?: return@narrow ServiceAnswer.Unreadable("no ownerId")
            val startedAtMs = result.long("startedAtMs")
                ?: return@narrow ServiceAnswer.Unreadable("no startedAtMs")
            val echoed = result.configuration()
            if (echoed != configuration) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries a configuration that is not the one that was sent " +
                        "(run $runId)",
                )
            }
            if (result.sensitiveParameters() != sensitiveParameters) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries sensitive parameter names that are not the ones that were sent " +
                        "(run $runId)",
                )
            }
            val echoedParameters = result.parameters()
            val expectedParameters = parameters.filterKeys { it !in sensitiveParameters.toSet() }
            if (echoedParameters != expectedParameters) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries parameter values that are not the ones that were sent " +
                        "(run $runId)",
                )
            }
            if (result.stashImports() != stashes) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries stash imports that are not the ones that were sent (run $runId)",
                )
            }
            val echoedToolProvider = result.text("toolProvider")
            if (echoedToolProvider != toolProvider) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries a tool provider that is not the one that was sent (run $runId)",
                )
            }
            ServiceAnswer.Answered(
                ServiceRunStart(
                    runId,
                    correlationId,
                    ownerId,
                    startedAtMs,
                    echoed,
                    echoedParameters,
                    echoedToolProvider,
                ),
            )
        }
    }

    /** The description of the parameters of [script], as [ServiceClient.describeParameters] documents it. */
    fun describeParameters(script: String): ServiceAnswer<ServiceParameterDescription> =
        exchange.ask(ServiceRequest.DescribeParameters(schema, script)).narrow { result ->
            val description = result["description"] as? JsonObject
                ?: return@narrow ServiceAnswer.Unreadable("no description")
            val contract = result["contract"]?.let { ParameterContractCodec.decodeParameterContract(it) }
                ?: return@narrow ServiceAnswer.Unreadable("no contract")
            val contractSha256 = (result["contractSha256"] as? JsonPrimitive)?.contentOrNull
                ?: return@narrow ServiceAnswer.Unreadable("no contract digest")
            if (contractSha256 != ServiceCodec.parameterContractDigest(contract)) {
                return@narrow ServiceAnswer.Unreadable(
                    "the contract the answer carries is not the one its digest names",
                )
            }
            ServiceAnswer.Answered(ServiceParameterDescription(schema, description, contract, contractSha256))
        }

    /** Where the configuration of the run [runId] came from, as [ServiceClient.runConfiguration] documents it. */
    fun runConfiguration(runId: String): ServiceAnswer<ServiceRunConfiguration> =
        exchange.ask(ServiceRequest.RunConfigurationQuery(schema, runId)).narrow { result ->
            val answeredRun = result.text("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val digest = result.text("digest")
                ?: return@narrow ServiceAnswer.Unreadable("no digest")
            val precedence = (result["precedence"] as? JsonArray)?.map { origin ->
                (origin as? JsonPrimitive)?.contentOrNull
                    ?: return@narrow ServiceAnswer.Unreadable("an origin that cannot be read")
            } ?: return@narrow ServiceAnswer.Unreadable("no precedence")
            val entries = (result["entries"] as? JsonArray)?.map { entry ->
                val item = entry as? JsonObject
                    ?: return@narrow ServiceAnswer.Unreadable("an entry that cannot be read")
                ServiceConfigurationEntry(
                    name = item.text("name")
                        ?: return@narrow ServiceAnswer.Unreadable("an entry with no name"),
                    origin = item.text("origin")
                        ?: return@narrow ServiceAnswer.Unreadable("an entry with no origin"),
                    type = item.text("type")
                        ?: return@narrow ServiceAnswer.Unreadable("an entry with no type"),
                )
            } ?: return@narrow ServiceAnswer.Unreadable("no entries")
            ServiceAnswer.Answered(
                ServiceRunConfiguration(
                    runId = answeredRun,
                    digest = digest,
                    precedence = precedence,
                    entries = entries,
                    provider = result.text("provider"),
                    revision = result.text("revision"),
                    sourceDigest = result.text("sourceDigest"),
                ),
            )
        }

    /** Cancels the run [runId] as [ServiceClient.cancelRun] documents it. */
    fun cancelRun(runId: String, reason: String?): ServiceAnswer<ServiceRunCancel> =
        exchange.ask(ServiceRequest.CancelRun(schema, runId, reason)).narrow { result ->
            val answered = result.string("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val outcome = result.string("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            val terminalAtMs = result.long("terminalAtMs")
                ?: return@narrow ServiceAnswer.Unreadable("no terminalAtMs")
            ServiceAnswer.Answered(ServiceRunCancel(answered, outcome, terminalAtMs))
        }

    /** The questions of [runId] that are waiting, as [ServiceClient.pendingInputs] documents them. */
    fun pendingInputs(runId: String): ServiceAnswer<List<ServiceInputQuestion>> =
        exchange.ask(ServiceRequest.ListInputs(schema, runId)).narrow { result ->
            val items = result["inputs"] as? JsonArray
                ?: return@narrow ServiceAnswer.Unreadable("no inputs")
            val questions = items.map { item ->
                (item as? JsonObject)?.question()
                    ?: return@narrow ServiceAnswer.Unreadable("a question that cannot be read")
            }
            ServiceAnswer.Answered(questions)
        }

    /** Answers the question [opId] of [runId] as [ServiceClient.answerInput] documents it. */
    fun answerInput(
        runId: String,
        opId: String,
        decision: ServiceInputDecision,
        message: String?,
    ): ServiceAnswer<ServiceInputAnswer> =
        exchange.ask(ServiceRequest.AnswerInput(schema, runId, opId, decision, message)).narrow { result ->
            val answeredRun = result.text("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val answeredOp = result.text("opId")
                ?: return@narrow ServiceAnswer.Unreadable("no opId")
            val recorded = result.text("decision")?.let(ServiceInputDecision::ofWord)
                ?: return@narrow ServiceAnswer.Unreadable("no decision")
            val outcome = result.text("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceInputAnswer(answeredRun, answeredOp, recorded, outcome))
        }
}

/**
 * The answer narrowed to the value the caller asked for.
 *
 * The negatives are carried over UNCHANGED: a refusal stays a refusal and an unreachable service
 * stays unreachable, whatever the caller was going to do with the value.
 */
private fun <T> ServiceAnswer<JsonObject>.narrow(
    read: (JsonObject) -> ServiceAnswer<T>,
): ServiceAnswer<T> = when (this) {
    is ServiceAnswer.Answered -> read(value)
    is ServiceAnswer.Refused -> ServiceAnswer.Refused(refusal)
    is ServiceAnswer.Unreachable -> ServiceAnswer.Unreachable(endpoint, detail)
    is ServiceAnswer.Unreadable -> ServiceAnswer.Unreadable(detail)
    ServiceAnswer.TimedOut -> ServiceAnswer.TimedOut
}

/**
 * The configuration the answer carries, or null when the answer carries one that cannot be read.
 *
 * An ABSENT field is read as an EMPTY configuration, and that is the whole point of the reading: a
 * service that does not know the field leaves it out, and the client that sent a configuration has
 * to see the difference. A field that is present and is not an object of primitives is `null`,
 * because a value the client cannot read is not a value it may compare.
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

/**
 * The parameter values the answer carries, or null when the answer carries ones that cannot be read.
 *
 * The reading is the configuration's, for the same reason: an ABSENT field is read as NO values, so
 * a service that does not know the field leaves it out and the client that sent values sees the
 * difference instead of a silent success.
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

/**
 * The stash import names the answer carries, or null when it carries ones that cannot be read.
 * An ABSENT field is NO names, so a service that does not know the field is told apart from one
 * that placed the imports.
 */
private fun JsonObject.stashImports(): List<String>? {
    val element = this["stashes"] ?: return emptyList()
    val entries = element as? JsonArray ?: return null
    return entries.map { entry -> (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
}

/**
 * The sensitive parameter NAMES the answer carries, or null when it carries ones that cannot be read.
 * An ABSENT field is NO names —the start that always was— so a service that does not know the field
 * is told apart from one that honoured the declaration, and the values are never read here at all:
 * the echo of a sensitive declaration is names only.
 */
private fun JsonObject.sensitiveParameters(): List<String>? {
    val element = this["sensitiveParameters"] ?: return emptyList()
    val entries = element as? JsonArray ?: return null
    return entries.map { entry -> (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
}

/**
 * The question this object describes, or null when it lacks a mandatory fact.
 *
 * The optional facts —the label, the declared submitter and the expiry— are read as absent when
 * they are null or missing. The mandatory ones are not defaulted: a question that cannot say which
 * operation it is cannot be answered, and showing it would invite an answer that names nothing.
 */
private fun JsonObject.question(): ServiceInputQuestion? {
    return ServiceInputQuestion(
        opId = text("opId") ?: return null,
        message = text("message") ?: return null,
        ok = text("ok") ?: return null,
        id = text("id"),
        declaredSubmitter = text("declaredSubmitter"),
        publishedAtMs = number("publishedAtMs") ?: return null,
        expiresAtMs = number("expiresAtMs"),
    )
}
