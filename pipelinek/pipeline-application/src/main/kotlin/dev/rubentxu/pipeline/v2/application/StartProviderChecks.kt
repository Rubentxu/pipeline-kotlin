package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceRefusal

/**
 * Why a credential or tool provider a start names cannot serve it.
 *
 * The checks are pure —they read the collaborators the service was composed with and the
 * sessions alive in them, and ask the controller for nothing— so a start is refused before
 * it becomes a claim, by the name of the missing piece: the client's text when the name is
 * not legal or the session is not registered, the operator's when the capability was not
 * composed. A start refused here never runs with another source instead.
 *
 * @param collaborators what the supervisor was composed with.
 */
internal class StartProviderChecks(
    private val collaborators: ServiceCollaborators,
) {

    /**
     * Why the credential provider the request names cannot serve it, or null when it can.
     *
     * The order is the order of the remedies: a name that is not a name is the client's text; a
     * service that was not started to serve credential sessions, or that grants no credential to
     * any client, is the operator's; and a controller that is not registered is the client's
     * again. Nothing here is asked of the controller, and nothing falls back to another provider.
     */
    fun checkCredentialProvider(request: ServiceStartRequest): ServiceRefusal? {
        val name = request.credentialProvider ?: return null
        val sessions = collaborators.credentialSessions
        val refusal = when {
            !isLegalProviderName(name) -> "credential-provider-name-illegal" to
                "the name of a credential provider matches $PROVIDER_NAME_SHAPE"

            sessions == null -> CredentialProviderOperations.REASON_NOT_COMPOSED to
                "this service was not started to serve credential sessions"

            collaborators.brokers == null -> "credential-brokers-not-composed" to
                "no authorization of this service grants a credential, so its runs have no broker"

            request.credentialDigest.isBlank() || !sessions.hasSession(request.credentialDigest, name) ->
                "provider-not-registered" to
                    "no live session of the credential provider '$name' exists for this credential"

            else -> return null
        }
        return ServiceRefusal.CredentialProviderRefused(refusal.first, refusal.second)
    }

    /**
     * Why the tool provider the request names cannot serve it, or null when it can.
     *
     * The same order and the same remedies as [checkCredentialProvider]: a name that is not a
     * name is the client's text; a service that was not started to serve tool sessions, or that
     * has nowhere to open the broker of a run, is the operator's; and a controller that is not
     * registered is the client's again. Nothing here is asked of the controller, and a start
     * refused here never runs its tools from the local installations instead.
     */
    /**
     * Why a credential or tool provider the request names cannot serve it, or null when it can.
     *
     * Both checks, in the order of their remedies: credentials first, tools second. A start is
     * refused by the first missing controller it named.
     */
    fun checkProviders(request: ServiceStartRequest): ServiceRefusal? =
        checkCredentialProvider(request) ?: checkToolProvider(request)

    fun checkToolProvider(request: ServiceStartRequest): ServiceRefusal? {
        val name = request.toolProvider ?: return null
        val sessions = collaborators.toolSessions
        val refusal = when {
            !isLegalProviderName(name) -> "tool-provider-name-illegal" to
                "the name of a tool provider matches $PROVIDER_NAME_SHAPE"

            sessions == null -> ToolProviderOperations.REASON_NOT_COMPOSED to
                "this service was not started to serve tool sessions"

            collaborators.brokers == null && collaborators.brokersRoot == null ->
                "tool-brokers-not-composed" to
                    "this service has no place to open the tool broker of a run"

            request.credentialDigest.isBlank() || !sessions.hasSession(request.credentialDigest, name) ->
                "provider-not-registered" to
                    "no live session of the tool provider '$name' exists for this credential"

            else -> return null
        }
        return ServiceRefusal.ToolProviderRefused(refusal.first, refusal.second)
    }
}
