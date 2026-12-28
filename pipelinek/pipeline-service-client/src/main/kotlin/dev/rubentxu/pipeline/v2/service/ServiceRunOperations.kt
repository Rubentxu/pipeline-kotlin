package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeObservation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The operations about a run: its state, its start, its cancellation and the provenance of the
 * configuration it was started with.
 *
 * These are the implementation behind the facade of [ServiceClient]: the client keeps the public
 * signatures and their documentation, and the reading of each answer lives here, narrowed exactly
 * as a member would narrow it. The start reads back everything it sent —configuration, parameter
 * values, sensitive names, stash imports, tool provider— and any difference is
 * [ServiceAnswer.Unreadable] naming the run, because the run exists whether or not its answer
 * agreed with the request.
 */
internal object ServiceRunOperations {

    /** The state of [runId], as [ServiceClient.runState] documents it. */
    fun runState(client: ServiceClient, runId: String): ServiceAnswer<RuntimeObservation> =
        client.narrowAnswer(client.ask(ServiceRequest.RunState(client.schema, runId))) { result ->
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
        client: ServiceClient,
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
            val supported = client.narrowAnswer(client.ask(ServiceRequest.Version(client.schema))) { result ->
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
        return client.narrowAnswer(
            client.ask(
                ServiceRequest.StartRun(
                    schema = client.schema,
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
            ),
        ) { result ->
            val runId = result.string("runId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no runId")
            val correlationId = result.string("correlationId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no correlationId")
            val ownerId = result.string("ownerId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no ownerId")
            val startedAtMs = result.long("startedAtMs")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no startedAtMs")
            val echoed = result.configuration()
            if (echoed != configuration) {
                return@narrowAnswer ServiceAnswer.Unreadable(
                    "the answer carries a configuration that is not the one that was sent " +
                        "(run $runId)",
                )
            }
            if (result.sensitiveParameters() != sensitiveParameters) {
                return@narrowAnswer ServiceAnswer.Unreadable(
                    "the answer carries sensitive parameter names that are not the ones that were sent " +
                        "(run $runId)",
                )
            }
            val echoedParameters = result.parameters()
            val expectedParameters = parameters.filterKeys { it !in sensitiveParameters.toSet() }
            if (echoedParameters != expectedParameters) {
                return@narrowAnswer ServiceAnswer.Unreadable(
                    "the answer carries parameter values that are not the ones that were sent " +
                        "(run $runId)",
                )
            }
            if (result.stashImports() != stashes) {
                return@narrowAnswer ServiceAnswer.Unreadable(
                    "the answer carries stash imports that are not the ones that were sent (run $runId)",
                )
            }
            val echoedToolProvider = result.text("toolProvider")
            if (echoedToolProvider != toolProvider) {
                return@narrowAnswer ServiceAnswer.Unreadable(
                    "the answer carries a tool provider that is not the one that was sent (run $runId)",
                )
            }
            ServiceAnswer.Answered(
                ServiceRunStart(runId, correlationId, ownerId, startedAtMs, echoed, echoedParameters, echoedToolProvider),
            )
        }
    }

    /** Cancels the run [runId] as [ServiceClient.cancelRun] documents it. */
    fun cancelRun(
        client: ServiceClient,
        runId: String,
        reason: String?,
    ): ServiceAnswer<ServiceRunCancel> =
        client.narrowAnswer(client.ask(ServiceRequest.CancelRun(client.schema, runId, reason))) { result ->
            val answered = result.string("runId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no runId")
            val outcome = result.string("outcome")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no outcome")
            val terminalAtMs = result.long("terminalAtMs")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no terminalAtMs")
            ServiceAnswer.Answered(ServiceRunCancel(answered, outcome, terminalAtMs))
        }

    /** Where the configuration of the run [runId] came from, as [ServiceClient.runConfiguration] documents it. */
    fun runConfiguration(client: ServiceClient, runId: String): ServiceAnswer<ServiceRunConfiguration> =
        client.narrowAnswer(client.ask(ServiceRequest.RunConfigurationQuery(client.schema, runId))) { result ->
            val answeredRun = result.text("runId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no runId")
            val digest = result.text("digest")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no digest")
            val precedence = (result["precedence"] as? JsonArray)?.map { origin ->
                (origin as? JsonPrimitive)?.contentOrNull
                    ?: return@narrowAnswer ServiceAnswer.Unreadable("an origin that cannot be read")
            } ?: return@narrowAnswer ServiceAnswer.Unreadable("no precedence")
            val entries = (result["entries"] as? JsonArray)?.map { entry ->
                val item = entry as? JsonObject
                    ?: return@narrowAnswer ServiceAnswer.Unreadable("an entry that cannot be read")
                ServiceConfigurationEntry(
                    name = item.text("name")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("an entry with no name"),
                    origin = item.text("origin")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("an entry with no origin"),
                    type = item.text("type")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("an entry with no type"),
                )
            } ?: return@narrowAnswer ServiceAnswer.Unreadable("no entries")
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
}

/**
 * The configuration the answer carries, or null when the answer carries one
 * that cannot be read.
 *
 * An ABSENT field is read as an EMPTY configuration, and that is the whole
 * point of the reading: a service that does not know the field leaves it
 * out, and the client that sent a configuration has to see the difference.
 * A field that is present and is not an object of primitives is `null`,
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
 * The parameter values the answer carries, or null when the answer carries
 * ones that cannot be read.
 *
 * The reading is the configuration's, for the same reason: an ABSENT field is
 * read as NO values, so a service that does not know the field leaves it out
 * and the client that sent values sees the difference instead of a silent
 * success.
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
 * The sensitive parameter NAMES the answer carries, or null when it carries ones that cannot
 * be read. An ABSENT field is NO names —the start that always was— so a service that does not
 * know the field is told apart from one that honoured the declaration, and the values are
 * never read here at all: the echo of a sensitive declaration is names only.
 */
private fun JsonObject.sensitiveParameters(): List<String>? {
    val element = this["sensitiveParameters"] ?: return emptyList()
    val entries = element as? JsonArray ?: return null
    return entries.map { entry -> (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
}
