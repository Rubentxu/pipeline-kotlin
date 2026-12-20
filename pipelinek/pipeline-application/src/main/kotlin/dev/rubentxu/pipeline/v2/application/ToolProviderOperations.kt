package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceProtocol
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import dev.rubentxu.pipeline.v2.service.ServiceRequest
import dev.rubentxu.pipeline.v2.service.ServiceResponse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The answers to the operations of a tool provider session.
 *
 * ## What this owns
 *
 * The meaning of `tool.provider.register`, `.poll`, `.answer`, `.renew` and `.close`: which answer each
 * one produces and which refusal. The state lives in [ToolProviderSessions]; this class only
 * translates between the wire and that registry.
 *
 * ## Who the session belongs to
 *
 * Every operation is run for the credential that sent the request. The registry matches the
 * session against that owner, so a client that presents another credential cannot register a
 * name another one holds, cannot receive what another one was asked and cannot answer another
 * one's request. A request that arrives without a credential is refused: a session with no
 * owner would be one every anonymous start could reach.
 *
 * ## What it never does
 *
 * It never throws, because an exception would close the connection without saying why. It never
 * writes a descriptor anywhere: the descriptor is handed to the run that asked, verified there
 * again before anything is activated, and no refusal quotes its paths.
 */
internal class ToolProviderOperations(
    private val sessions: ToolProviderSessions?,
) {

    /** The answer to a request to REGISTER a tool provider session. */
    fun register(request: ServiceRequest.ToolRegister, credentialDigest: String?): ServiceResponse =
        withSessions(credentialDigest) { registry, owner ->
            when (val outcome = registry.register(owner, request.provider)) {
                is ProviderRegistrationOutcome.Registered -> answered(
                    buildJsonObject {
                        put("sessionId", JsonPrimitive(outcome.sessionId))
                        put("leaseMillis", JsonPrimitive(outcome.leaseMillis))
                    },
                )

                is ProviderRegistrationOutcome.Refused -> refused(outcome.reason, outcome.detail)
            }
        }

    /** The answer to a POLL: the acquisition or release a run is waiting on, or an idle answer. */
    fun poll(request: ServiceRequest.ToolPoll, credentialDigest: String?): ServiceResponse =
        withSessions(credentialDigest) { registry, owner ->
            when (val outcome = registry.poll(owner, request.sessionId, request.waitMillis)) {
                is ToolPollOutcome.Acquire -> answered(
                    buildJsonObject {
                        put("state", JsonPrimitive(ServiceOperations.POLL_ASKED))
                        put("requestId", JsonPrimitive(outcome.requestId))
                        put("correlationId", JsonPrimitive(outcome.correlationId))
                        put("attempt", JsonPrimitive(outcome.acquisitionOrdinal))
                        put("acquisitionOrdinal", JsonPrimitive(outcome.acquisitionOrdinal))
                        put("budgetMillis", JsonPrimitive(outcome.budgetMillis))
                        put("totalBudgetMillis", JsonPrimitive(outcome.totalBudgetMillis))
                        put("idempotencyKey", JsonPrimitive(outcome.idempotencyKey))
                        put(
                            "requirement",
                            buildJsonObject {
                                put("name", JsonPrimitive(outcome.requirement.name))
                                put("version", JsonPrimitive(outcome.requirement.version))
                                outcome.requirement.digest?.let { put("digest", JsonPrimitive(it.value)) }
                            },
                        )
                    },
                )

                is ToolPollOutcome.Released -> answered(
                    buildJsonObject {
                        put("state", JsonPrimitive(POLL_RELEASED))
                        put("idempotencyKey", JsonPrimitive(outcome.idempotencyKey))
                        put("correlationId", JsonPrimitive(outcome.correlationId))
                        put("name", JsonPrimitive(outcome.name))
                        put("version", JsonPrimitive(outcome.version))
                    },
                )

                is ToolPollOutcome.Idle ->
                    answered(buildJsonObject { put("state", JsonPrimitive(ServiceOperations.POLL_IDLE)) })

                is ToolPollOutcome.Refused -> refused(outcome.reason, outcome.detail)
            }
        }

    /** The answer to the ANSWER of a provider: the grant of the release a poll asked for, or its denial. */
    fun answer(request: ServiceRequest.ToolAnswer, credentialDigest: String?): ServiceResponse =
        withSessions(credentialDigest) { registry, owner ->
            acknowledged(
                request.sessionId,
                registry.answer(
                    owner,
                    request.sessionId,
                    request.requestId,
                    request.granted,
                    request.revision,
                    request.descriptor,
                    request.denial,
                ),
                ServiceOperations.OUTCOME_ANSWERED,
            )
        }

    /** The answer to a RENEWAL of the budget of an acquisition a poll asked for. */
    fun renew(request: ServiceRequest.ToolRenew, credentialDigest: String?): ServiceResponse =
        withSessions(credentialDigest) { registry, owner ->
            when (val outcome = registry.renew(owner, request.sessionId, request.requestId, request.extendMillis)) {
                is ToolRenewOutcome.Renewed -> answered(
                    buildJsonObject {
                        put("sessionId", JsonPrimitive(request.sessionId))
                        put("outcome", JsonPrimitive(OUTCOME_RENEWED))
                        put("budgetMillis", JsonPrimitive(outcome.budgetMillis))
                        put("totalBudgetMillis", JsonPrimitive(outcome.totalBudgetMillis))
                    },
                )

                is ToolRenewOutcome.Refused -> refused(outcome.reason, outcome.detail)
            }
        }

    /** The answer to the CLOSE of a tool provider session. */
    fun close(request: ServiceRequest.ToolClose, credentialDigest: String?): ServiceResponse =
        withSessions(credentialDigest) { registry, owner ->
            acknowledged(request.sessionId, registry.close(owner, request.sessionId), ServiceOperations.OUTCOME_CLOSED)
        }

    private fun acknowledged(sessionId: String, outcome: ProviderSessionOutcome, word: String): ServiceResponse =
        when (outcome) {
            is ProviderSessionOutcome.Accepted -> answered(
                buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("outcome", JsonPrimitive(word))
                },
            )

            is ProviderSessionOutcome.Refused -> refused(outcome.reason, outcome.detail)
        }

    /**
     * Runs [action] for the credential that sent the request, or refuses.
     *
     * A failure inside the action is a refusal with a fixed text: the message of a failure may
     * name paths or values and it does not travel.
     */
    private fun withSessions(
        credentialDigest: String?,
        action: (ToolProviderSessions, String) -> ServiceResponse,
    ): ServiceResponse {
        val registry = sessions
            ?: return refused(REASON_NOT_COMPOSED, "this service was not started to serve tool sessions")
        val owner = credentialDigest?.takeIf { it.isNotBlank() }
            ?: return refused(REASON_CREDENTIAL_MISSING, "a tool session belongs to a credential")
        return try {
            action(registry, owner)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            refused(REASON_FAILED, "the operation on the tool session failed")
        } catch (_: Exception) {
            refused(REASON_FAILED, "the operation on the tool session failed")
        }
    }

    private fun refused(reason: String, detail: String): ServiceResponse =
        ServiceResponse.Refused(ServiceProtocol.SCHEMA, ServiceRefusal.ToolProviderRefused(reason, detail))

    private fun answered(result: JsonObject): ServiceResponse = ServiceResponse.Answered(ServiceProtocol.SCHEMA, result)

    internal companion object {
        /** The service was not started to serve tool sessions. */
        const val REASON_NOT_COMPOSED: String = "tool-sessions-not-composed"

        /** An operation arrived without the credential that would own the session. */
        const val REASON_CREDENTIAL_MISSING: String = "tool-session-credential-missing"

        /** An operation on a tool session failed in a way nobody foresaw. */
        const val REASON_FAILED: String = "tool-session-operation-failed"

        /** The state word of a poll that found a release of a held acquisition. */
        const val POLL_RELEASED: String = "released"

        /** The outcome word of an acquisition whose budget was renewed. */
        const val OUTCOME_RENEWED: String = "renewed"
    }
}
