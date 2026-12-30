package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The operations of a provider session: a session identifier and a poll in, a question or an
 * acknowledgement out.
 *
 * This owner concentrates the whole `SessionId+Poll -> Question/Ack` tramo behind the facade of
 * [ServiceClient]: the client keeps the public signatures and their documentation, and the
 * reading of each answer lives here, for the configuration sessions and the credential sessions
 * alike. It depends only on the [ServiceExchange] and the [schema] vocabulary the requests
 * carry —the narrowest port that already exists— and never on the whole client, so a session
 * operation cannot reach a street, a run operation or anything else the facade happens to offer.
 * The exchange owns the travelling and translates the failures next to the effect; this owner
 * narrows each answered document to the value the caller asked for, and a document that cannot
 * be read that way is [ServiceAnswer.Unreadable] here, where it was read.
 *
 * A session is answered once, and closing is its own operation: closing after an answer that
 * failed sends the close and nothing else, so a close never re-sends a concession the caller
 * already tried to hand over.
 */
internal class ProviderSession(
    /** The exchange every session question travels on. */
    private val exchange: ServiceExchange,
    /** The schema the session requests speak. */
    private val schema: String,
) {

    /** Registers a configuration provider session as [ServiceClient.registerProvider] documents it. */
    fun registerProvider(
        provider: String,
        keys: List<ServiceProviderKey>,
    ): ServiceAnswer<ServiceProviderSession> =
        exchange.ask(ServiceRequest.ProviderRegister(schema, provider, keys)).narrow { result ->
            val sessionId = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val leaseMillis = result.number("leaseMillis")
                ?: return@narrow ServiceAnswer.Unreadable("no leaseMillis")
            ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
        }

    /** Asks the configuration session [sessionId] as [ServiceClient.pollProvider] documents it. */
    fun pollProvider(
        sessionId: String,
        waitMillis: Long,
    ): ServiceAnswer<ServiceProviderPoll> =
        exchange.ask(ServiceRequest.ProviderPoll(schema, sessionId, waitMillis)).narrow { result ->
            when (result.text("state")) {
                "idle" -> ServiceAnswer.Answered(ServiceProviderPoll.Idle)
                "asked" -> {
                    val requestId = result.text("requestId")
                        ?: return@narrow ServiceAnswer.Unreadable("no requestId")
                    val names = result["keys"] as? JsonArray
                        ?: return@narrow ServiceAnswer.Unreadable("no keys")
                    val keys = names.map { name ->
                        (name as? JsonPrimitive)?.contentOrNull
                            ?: return@narrow ServiceAnswer.Unreadable("a key that cannot be read")
                    }
                    ServiceAnswer.Answered(ServiceProviderPoll.Asked(requestId, keys))
                }
                else -> ServiceAnswer.Unreadable("no state")
            }
        }

    /** Answers what the poll asked as [ServiceClient.answerProvider] documents it. */
    fun answerProvider(
        sessionId: String,
        requestId: String,
        revision: String,
        values: Map<String, String>,
    ): ServiceAnswer<ServiceProviderAck> =
        exchange.ask(
            ServiceRequest.ProviderAnswer(schema, sessionId, requestId, revision, values),
        ).narrow { result ->
            val answeredSession = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val outcome = result.text("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceProviderAck(answeredSession, outcome))
        }

    /** Closes the configuration session [sessionId] as [ServiceClient.closeProvider] documents it. */
    fun closeProvider(sessionId: String): ServiceAnswer<ServiceProviderAck> =
        exchange.ask(ServiceRequest.ProviderClose(schema, sessionId)).narrow { result ->
            val closedSession = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val outcome = result.text("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceProviderAck(closedSession, outcome))
        }

    /** Registers a credential provider session as [ServiceClient.registerCredentialProvider] documents it. */
    fun registerCredentialProvider(
        provider: String,
    ): ServiceAnswer<ServiceProviderSession> =
        exchange.ask(ServiceRequest.CredentialRegister(schema, provider)).narrow { result ->
            val sessionId = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val leaseMillis = result.number("leaseMillis")
                ?: return@narrow ServiceAnswer.Unreadable("no leaseMillis")
            ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
        }

    /** Asks the credential session [sessionId] as [ServiceClient.pollCredentialProvider] documents it. */
    fun pollCredentialProvider(
        sessionId: String,
        waitMillis: Long,
    ): ServiceAnswer<ServiceCredentialPoll> =
        exchange.ask(ServiceRequest.CredentialPoll(schema, sessionId, waitMillis)).narrow { result ->
            when (result.text("state")) {
                "idle" -> ServiceAnswer.Answered(ServiceCredentialPoll.Idle)
                "asked" -> ServiceAnswer.Answered(
                    ServiceCredentialPoll.Asked(
                        requestId = result.text("requestId")
                            ?: return@narrow ServiceAnswer.Unreadable("no requestId"),
                        correlationId = result.text("correlationId")
                            ?: return@narrow ServiceAnswer.Unreadable("no correlationId"),
                        credentialId = result.text("credentialId")
                            ?: return@narrow ServiceAnswer.Unreadable("no credentialId"),
                        kind = result.text("kind")
                            ?: return@narrow ServiceAnswer.Unreadable("no kind"),
                    ),
                )
                else -> ServiceAnswer.Unreadable("no state")
            }
        }

    /** Hands the credential [value] over as [ServiceClient.grantCredential] documents it. */
    fun grantCredential(
        sessionId: String,
        requestId: String,
        value: ByteArray,
    ): ServiceAnswer<ServiceProviderAck> =
        answerCredential(
            ServiceRequest.CredentialAnswer(
                schema = schema,
                sessionId = sessionId,
                requestId = requestId,
                granted = true,
                value = java.util.Base64.getEncoder().encodeToString(value),
            ),
        )

    /** Refuses the credential asked by [requestId] as [ServiceClient.denyCredential] documents it. */
    fun denyCredential(
        sessionId: String,
        requestId: String,
    ): ServiceAnswer<ServiceProviderAck> =
        answerCredential(
            ServiceRequest.CredentialAnswer(
                schema = schema,
                sessionId = sessionId,
                requestId = requestId,
                granted = false,
                value = null,
            ),
        )

    /** Closes the credential session [sessionId] as [ServiceClient.closeCredentialProvider] documents it. */
    fun closeCredentialProvider(sessionId: String): ServiceAnswer<ServiceProviderAck> =
        exchange.ask(ServiceRequest.CredentialClose(schema, sessionId)).narrow { result ->
            acknowledgement(result)
        }

    private fun answerCredential(
        request: ServiceRequest.CredentialAnswer,
    ): ServiceAnswer<ServiceProviderAck> =
        exchange.ask(request).narrow { result -> acknowledgement(result) }

    /**
     * The acknowledgement of an answer or of a close: the session it names and its outcome, or
     * an answer that cannot be read as either.
     */
    private fun acknowledgement(result: JsonObject): ServiceAnswer<ServiceProviderAck> {
        val session = result.text("sessionId") ?: return ServiceAnswer.Unreadable("no sessionId")
        val outcome = result.text("outcome") ?: return ServiceAnswer.Unreadable("no outcome")
        return ServiceAnswer.Answered(ServiceProviderAck(session, outcome))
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
