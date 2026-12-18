package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The operations of a tool provider session on [ServiceClient]: the controller side of the
 * `withTools` scope under a connected provider.
 *
 * These live apart from the body of the client for the same reason the wire of a provider
 * session lives in its own object: the session is one concern with its own vocabulary —
 * register, poll, grant, deny, close — and keeping its operations together keeps the client
 * itself about the runs and their streets.
 *
 * Every operation speaks to the same service the client was built for, under the same
 * credential, and narrows its answer exactly as a member would: a refusal stays a refusal
 * and an answer in a shape nobody asked for is [ServiceAnswer.Unreadable].
 */

/**
 * Registers a tool provider session named [provider].
 *
 * ## What a session is
 *
 * A lease the service holds for as long as the client keeps polling it, like the session of
 * [ServiceClient.registerCredentialProvider]. The releases stay with the client: a run that is started with
 * `toolProvider = provider` asks the session for a release at the moment a `withTools` scope
 * needs one, and the client answers with the descriptor of a release already installed on
 * the machine the run executes on, or denies the ask. The service transports the descriptor;
 * it never installs anything.
 *
 * ## Who can ask it
 *
 * Only a run started with the SAME credential as this client. A session is registered under
 * the credential of this client, so a client that presents another one can neither register
 * a name this one holds nor answer what this one was asked.
 *
 * ## What is refused
 *
 * A name that is not legal, a name a live session of the same credential already holds, a
 * service that was not started to serve tool sessions —refused by name, so a client can tell
 * a service without the capability from one that merely refused this session—, and a
 * credential that is not allowed to start runs.
 */
fun ServiceClient.registerToolProvider(provider: String): ServiceAnswer<ServiceProviderSession> =
    narrowAnswer(ask(ServiceRequest.ToolRegister(schema, provider))) { result ->
        val sessionId = result.toolText("sessionId")
            ?: return@narrowAnswer ServiceAnswer.Unreadable("no sessionId")
        val leaseMillis = result.toolNumber("leaseMillis")
            ?: return@narrowAnswer ServiceAnswer.Unreadable("no leaseMillis")
        ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
    }

/**
 * Asks the tool session [sessionId] whether a run is waiting for a tool, or released one,
 * holding the call for at most [waitMillis].
 *
 * The service caps the wait with its own limit, and the call renews the lease of the session.
 * A client that polls less often than the lease lets the session lapse, and a run that was
 * waiting for it is refused the tool: there is no fallback to the local installations.
 *
 * An acquisition the service hands over may carry the relative budget of the ask: the time
 * left of its slice and the time until it can no longer be renewed. A service that
 * communicates none hands the ask over exactly as it always did, and the acquisition then
 * carries no budget: renewing it is impossible and its silent deadline still applies.
 */
fun ServiceClient.pollToolProvider(sessionId: String, waitMillis: Long): ServiceAnswer<ServiceToolPoll> =
    narrowAnswer(ask(ServiceRequest.ToolPoll(schema, sessionId, waitMillis))) { result ->
        when (result.toolText("state")) {
            "idle" -> ServiceAnswer.Answered(ServiceToolPoll.Idle)
            "asked" -> {
                val attempt = result.toolLong("attempt")
                    ?: return@narrowAnswer ServiceAnswer.Unreadable("no attempt")
                // The ordinal travels under its own name beside the older word; a line that
                // names two numbers names one ask, so a disagreement is unreadable.
                val ordinal = if ("acquisitionOrdinal" in result) {
                    result.toolCount("acquisitionOrdinal")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no acquisitionOrdinal")
                } else {
                    attempt
                }
                if (ordinal != attempt) {
                    return@narrowAnswer ServiceAnswer.Unreadable("acquisitionOrdinal disagrees with attempt")
                }
                val budgetMillis = if ("budgetMillis" in result) {
                    result.toolCount("budgetMillis")?.takeIf { it >= 0L }
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no budgetMillis")
                } else {
                    null
                }
                val totalBudgetMillis = if ("totalBudgetMillis" in result) {
                    result.toolCount("totalBudgetMillis")?.takeIf { it >= 0L }
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no totalBudgetMillis")
                } else {
                    null
                }
                ServiceAnswer.Answered(
                    ServiceToolPoll.Acquire(
                        requestId = result.toolText("requestId")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no requestId"),
                        correlationId = result.toolText("correlationId")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no correlationId"),
                        attempt = attempt,
                        idempotencyKey = result.toolText("idempotencyKey")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no idempotencyKey"),
                        requirement = toolRequirementOf(result["requirement"] as? JsonObject)
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no requirement"),
                        budgetMillis = budgetMillis,
                        totalBudgetMillis = totalBudgetMillis,
                    ),
                )
            }
            "released" -> ServiceAnswer.Answered(
                ServiceToolPoll.Release(
                    idempotencyKey = result.toolText("idempotencyKey")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no idempotencyKey"),
                    correlationId = result.toolText("correlationId")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no correlationId"),
                    name = result.toolText("name")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no name"),
                    version = result.toolText("version")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no version"),
                ),
            )
            else -> ServiceAnswer.Unreadable("no state")
        }
    }

/**
 * Hands over the release [materialization] for the request [requestId], read from the
 * definition at [revision], and nothing else.
 *
 * ## What travels
 *
 * The descriptor of the release —where it is installed on this machine, which of its
 * directories go on `PATH` and what it exports— and the revision of the definition it was
 * read from. The release itself does not travel: it is already on the machine, and the run
 * verifies the descriptor against the requirement it asked with before it activates
 * anything.
 *
 * ## What it is
 *
 * A request is answered ONCE. A second answer to the same [requestId], an answer from
 * another credential and an answer after the request expired are refused.
 */
fun ServiceClient.grantTool(
    sessionId: String,
    requestId: String,
    revision: String,
    materialization: dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization,
): ServiceAnswer<ServiceProviderAck> =
    answerTool(
        ServiceRequest.ToolAnswer(
            schema = schema,
            sessionId = sessionId,
            requestId = requestId,
            granted = true,
            revision = revision,
            descriptor = ServiceToolDescriptor(
                name = materialization.release.name,
                version = materialization.release.version,
                digest = materialization.release.digest.value,
                root = materialization.root,
                binDirectories = materialization.binDirectories,
                exports = materialization.exports,
            ),
            denial = null,
        ),
    )

/**
 * Refuses to hand out the tool asked by the request [requestId], for the reason [denial].
 *
 * The run that was waiting is refused the tool at once and does not fall back to the local
 * installations. The denial carries a case of [ServiceToolDenial] and nothing of the backend
 * that was asked.
 */
fun ServiceClient.denyTool(
    sessionId: String,
    requestId: String,
    denial: ServiceToolDenial,
): ServiceAnswer<ServiceProviderAck> =
    answerTool(
        ServiceRequest.ToolAnswer(
            schema = schema,
            sessionId = sessionId,
            requestId = requestId,
            granted = false,
            revision = null,
            descriptor = null,
            denial = denial,
        ),
    )

/**
 * Renews the budget of the acquisition [requestId] of the session [sessionId] by up to
 * [extendMillis].
 *
 * A provider that is still working —installing, typically— renews instead of racing the
 * slice the poll communicated. Zero asks for the slice the service grants by default. The
 * answer carries the relative budget that remains; a service caps the slice to its own limit
 * and to the bound of the whole ask, which the deadline of the run may tighten, and refuses a
 * renewal that finds the budget spent instead of granting time that does not exist.
 *
 * ## What is refused
 *
 * A request that already expired or was already answered is refused by name, told apart from
 * one that never existed. A service that does not serve renewals refuses the operation as
 * unknown, and this client names that combination instead: the budget has no support there,
 * and a client that needs the time for a long installation must learn it before it starts
 * working, not when its answer arrives after a deadline nobody communicated.
 */
fun ServiceClient.renewToolAcquire(
    sessionId: String,
    requestId: String,
    extendMillis: Long = 0L,
): ServiceAnswer<ServiceAcquireRenewal> {
    if (extendMillis < 0L) {
        return ServiceAnswer.Unreadable("extendMillis is negative")
    }
    val answer = narrowAnswer(
        ask(ServiceRequest.ToolRenew(schema, sessionId, requestId, extendMillis)),
    ) { result ->
        val echoed = result.toolText("sessionId")
            ?: return@narrowAnswer ServiceAnswer.Unreadable("no sessionId")
        if (result.toolText("outcome") != "renewed") {
            return@narrowAnswer ServiceAnswer.Unreadable("no outcome")
        }
        val budgetMillis = result.toolCount("budgetMillis")?.takeIf { it >= 0L }
            ?: return@narrowAnswer ServiceAnswer.Unreadable("no budgetMillis")
        val totalBudgetMillis = result.toolCount("totalBudgetMillis")?.takeIf { it >= 0L }
            ?: return@narrowAnswer ServiceAnswer.Unreadable("no totalBudgetMillis")
        ServiceAnswer.Answered(ServiceAcquireRenewal(echoed, budgetMillis, totalBudgetMillis))
    }
    // An unknown operation is the whole answer a service without renewals can give; naming the
    // missing support is more useful than forwarding the generic word.
    return if (answer is ServiceAnswer.Refused && answer.refusal == ServiceRefusal.UnknownOp) {
        ServiceAnswer.Refused(
            ServiceRefusal.ToolProviderRefused(
                "acquire-budget-not-supported",
                "this service does not serve tool acquire renewals",
            ),
        )
    } else {
        answer
    }
}

/**
 * Closes the tool session [sessionId] instead of letting its lease lapse.
 *
 * A run that is waiting for the session is refused the tool at once, with the reason that
 * the provider is gone.
 */
fun ServiceClient.closeToolProvider(sessionId: String): ServiceAnswer<ServiceProviderAck> =
    narrowAnswer(ask(ServiceRequest.ToolClose(schema, sessionId))) { result -> acknowledgement(result) }

private fun ServiceClient.answerTool(request: ServiceRequest.ToolAnswer): ServiceAnswer<ServiceProviderAck> =
    narrowAnswer(ask(request)) { result -> acknowledgement(result) }

/**
 * The requirement the poll result carries, or null when it carries none that can be read.
 *
 * The requirement is a declaration of the run: its name and version are single path
 * segments and its digest, when it pins one, travels as text. A document that does not
 * hold that shape is not a requirement a controller could answer.
 */
private fun toolRequirementOf(entry: JsonObject?): dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement? {
    if (entry == null) return null
    val name = entry.toolText("name") ?: return null
    val version = entry.toolText("version") ?: return null
    val digest = entry.toolText("digest")?.let { text ->
        try {
            dev.rubentxu.pipeline.v2.domain.Digest(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
    }
    return try {
        dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement(name, version, digest)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The text [key] holds, or null when it holds a null, nothing, or something that is not a primitive. */
private fun JsonObject.toolText(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

/** The number [key] holds, or null when it holds a null, nothing, or something that is not a number. */
private fun JsonObject.toolNumber(key: String): Long? = toolText(key)?.toLongOrNull()

/** The long [key] holds, or null when it does not hold one. */
private fun JsonObject.toolLong(key: String): Long? =
    this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()

/** The count [key] holds as a number, or null when it holds anything else. */
private fun JsonObject.toolCount(key: String): Long? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
