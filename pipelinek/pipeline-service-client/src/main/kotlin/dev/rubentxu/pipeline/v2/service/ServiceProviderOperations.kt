package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The operations of a provider session on [ServiceClient]: the configuration sessions and the
 * credential sessions a client registers and polls.
 *
 * These are the implementation behind the facade of the client: the client keeps the public
 * signatures and their documentation, and the reading of each answer lives here, narrowed exactly
 * as a member would narrow it. A session is one concern with its own vocabulary —register, poll,
 * answer, grant, deny, close— and the acknowledgement of an answer or a close is read by the
 * client itself, so every session family narrows its answers the same way.
 */
internal object ServiceProviderOperations {

    /** Registers a configuration provider session as [ServiceClient.registerProvider] documents it. */
    fun registerProvider(
        client: ServiceClient,
        provider: String,
        keys: List<ServiceProviderKey>,
    ): ServiceAnswer<ServiceProviderSession> =
        client.narrowAnswer(client.ask(ServiceRequest.ProviderRegister(client.schema, provider, keys))) { result ->
            val sessionId = result.text("sessionId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no sessionId")
            val leaseMillis = result.number("leaseMillis")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no leaseMillis")
            ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
        }

    /** Asks the configuration session [sessionId] as [ServiceClient.pollProvider] documents it. */
    fun pollProvider(
        client: ServiceClient,
        sessionId: String,
        waitMillis: Long,
    ): ServiceAnswer<ServiceProviderPoll> =
        client.narrowAnswer(client.ask(ServiceRequest.ProviderPoll(client.schema, sessionId, waitMillis))) { result ->
            when (result.text("state")) {
                "idle" -> ServiceAnswer.Answered(ServiceProviderPoll.Idle)
                "asked" -> {
                    val requestId = result.text("requestId")
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no requestId")
                    val names = result["keys"] as? JsonArray
                        ?: return@narrowAnswer ServiceAnswer.Unreadable("no keys")
                    val keys = names.map { name ->
                        (name as? JsonPrimitive)?.contentOrNull
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("a key that cannot be read")
                    }
                    ServiceAnswer.Answered(ServiceProviderPoll.Asked(requestId, keys))
                }
                else -> ServiceAnswer.Unreadable("no state")
            }
        }

    /** Answers what the poll asked as [ServiceClient.answerProvider] documents it. */
    fun answerProvider(
        client: ServiceClient,
        sessionId: String,
        requestId: String,
        revision: String,
        values: Map<String, String>,
    ): ServiceAnswer<ServiceProviderAck> =
        client.narrowAnswer(
            client.ask(ServiceRequest.ProviderAnswer(client.schema, sessionId, requestId, revision, values)),
        ) { result ->
            val answeredSession = result.text("sessionId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no sessionId")
            val outcome = result.text("outcome")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceProviderAck(answeredSession, outcome))
        }

    /** Closes the configuration session [sessionId] as [ServiceClient.closeProvider] documents it. */
    fun closeProvider(client: ServiceClient, sessionId: String): ServiceAnswer<ServiceProviderAck> =
        client.narrowAnswer(client.ask(ServiceRequest.ProviderClose(client.schema, sessionId))) { result ->
            val closedSession = result.text("sessionId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no sessionId")
            val outcome = result.text("outcome")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceProviderAck(closedSession, outcome))
        }

    /** Registers a credential provider session as [ServiceClient.registerCredentialProvider] documents it. */
    fun registerCredentialProvider(
        client: ServiceClient,
        provider: String,
    ): ServiceAnswer<ServiceProviderSession> =
        client.narrowAnswer(client.ask(ServiceRequest.CredentialRegister(client.schema, provider))) { result ->
            val sessionId = result.text("sessionId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no sessionId")
            val leaseMillis = result.number("leaseMillis")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no leaseMillis")
            ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
        }

    /** Asks the credential session [sessionId] as [ServiceClient.pollCredentialProvider] documents it. */
    fun pollCredentialProvider(
        client: ServiceClient,
        sessionId: String,
        waitMillis: Long,
    ): ServiceAnswer<ServiceCredentialPoll> =
        client.narrowAnswer(client.ask(ServiceRequest.CredentialPoll(client.schema, sessionId, waitMillis))) { result ->
            when (result.text("state")) {
                "idle" -> ServiceAnswer.Answered(ServiceCredentialPoll.Idle)
                "asked" -> ServiceAnswer.Answered(
                    ServiceCredentialPoll.Asked(
                        requestId = result.text("requestId")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no requestId"),
                        correlationId = result.text("correlationId")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no correlationId"),
                        credentialId = result.text("credentialId")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no credentialId"),
                        kind = result.text("kind")
                            ?: return@narrowAnswer ServiceAnswer.Unreadable("no kind"),
                    ),
                )
                else -> ServiceAnswer.Unreadable("no state")
            }
        }

    /** Hands the credential [value] over as [ServiceClient.grantCredential] documents it. */
    fun grantCredential(
        client: ServiceClient,
        sessionId: String,
        requestId: String,
        value: ByteArray,
    ): ServiceAnswer<ServiceProviderAck> =
        answerCredential(
            client,
            ServiceRequest.CredentialAnswer(
                schema = client.schema,
                sessionId = sessionId,
                requestId = requestId,
                granted = true,
                value = java.util.Base64.getEncoder().encodeToString(value),
            ),
        )

    /** Refuses the credential asked by [requestId] as [ServiceClient.denyCredential] documents it. */
    fun denyCredential(
        client: ServiceClient,
        sessionId: String,
        requestId: String,
    ): ServiceAnswer<ServiceProviderAck> =
        answerCredential(
            client,
            ServiceRequest.CredentialAnswer(
                schema = client.schema,
                sessionId = sessionId,
                requestId = requestId,
                granted = false,
                value = null,
            ),
        )

    /** Closes the credential session [sessionId] as [ServiceClient.closeCredentialProvider] documents it. */
    fun closeCredentialProvider(client: ServiceClient, sessionId: String): ServiceAnswer<ServiceProviderAck> =
        client.narrowAnswer(client.ask(ServiceRequest.CredentialClose(client.schema, sessionId))) { result ->
            client.acknowledgement(result)
        }

    private fun answerCredential(
        client: ServiceClient,
        request: ServiceRequest.CredentialAnswer,
    ): ServiceAnswer<ServiceProviderAck> =
        client.narrowAnswer(client.ask(request)) { result -> client.acknowledgement(result) }
}
