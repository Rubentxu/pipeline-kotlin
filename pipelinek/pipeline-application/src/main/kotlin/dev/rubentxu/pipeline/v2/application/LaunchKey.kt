package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.service.ServiceProviderReference

/**
 * The provider bindings of a start, as the fingerprint reads them.
 *
 * Bundled because a fingerprint has one question per carrier —the configuration provider, the
 * credential provider, the tool provider, the stash imports— and the bindings are the answer
 * to that one question, not four arguments of the fingerprint.
 *
 * @property configurationProvider the configuration provider the request named.
 * @property credentialProvider the credential provider session the request named.
 * @property toolProvider the tool provider session the request named.
 * @property stashes the stash import names the request carried, in order.
 */
internal data class ProviderBindings(
    val configurationProvider: ServiceProviderReference? = null,
    val credentialProvider: String? = null,
    val toolProvider: String? = null,
    val stashes: List<String> = emptyList(),
)

/**
 * The key of a launch: the fingerprint of the request that was made and the
 * registry key a client stores its starts under.
 *
 * [digestOf] decides, from the facts already read —the names, the
 * configuration, the parameters and the providers the request named— whether
 * two requests are the same request. It reads nothing, claims nothing and
 * writes nothing: the caller performs the effect the decision enables, which
 * is claiming the registry key. [registryKeyOf] joins the credential's
 * digest with the client's own key, so the key a start is stored under
 * belongs to the client that chose it.
 *
 * The fingerprint of a request that names nothing has the shape it always
 * had: every carrier is appended only when the request carries something
 * for it, so the records of the starts that were written before are still
 * comparable with the ones that are written now.
 */
internal object LaunchKey {

    /**
     * The fingerprint of the request that is made.
     *
     * The two names the client controls and the configuration it
     * delivered, and nothing else: the policy, the deadline and the
     * argv are the service's, and a request that repeats with the same
     * names AND the same configuration IS the same request.
     *
     * The length of EACH name travels WITH it, because two different
     * pairs of names can produce the same text when they are simply
     * stuck together: `ab` with `c` is not `a` with `bc`. A name that
     * is absent is not the same as a name that is empty, and the
     * fingerprint says so with a length of `-1` for the absent one.
     *
     * The configuration travels in its CANONICAL form, which is
     * length-prefixed as well: a plain join would make
     * `{"A":"1","B":"2"}` and `{"A":"1\nB=2"}` the same request, and
     * the second request would then be answered with the run of the
     * first, running with the first's configuration.
     *
     * A request WITHOUT a configuration keeps the fingerprint it had
     * before the configuration existed: the suffix is only appended
     * when there is something to append, so the records of the starts
     * that were written before are still comparable with the ones that
     * are written now.
     */
    fun digestOf(
        script: String,
        workspace: String?,
        configuration: RunConfiguration = RunConfiguration.EMPTY,
        parameterContract: List<ParameterSpec> = emptyList(),
        parameters: Map<String, String> = emptyMap(),
        providers: ProviderBindings = ProviderBindings(),
        sensitiveParameters: List<String> = emptyList(),
    ): String {
        val base = workspace?.let { workspaceText ->
            script.length.toString() + ":" + script + "|" +
                workspaceText.length.toString() + ":" + workspaceText
        } ?: (script.length.toString() + ":" + script + "|-1:")
        val canonical = RunConfiguration.canonicalText(configuration.values)
        val withConfiguration = if (canonical.isEmpty()) {
            base
        } else {
            base + "#" + canonical.length.toString() + ":" + canonical
        }
        // The parameters travel in a carrier of their OWN, and the marker is
        // one the configuration's canonical text can never begin with: a
        // request that carries a configuration and a request that carries
        // parameters with the same texts are DIFFERENT requests, and a
        // fingerprint that could not tell them apart would answer the
        // second one with the run of the first.
        val parametersText = RunInputs.canonicalText(parameterContract, parameters)
        val withParameters = if (parametersText.isEmpty()) {
            withConfiguration
        } else {
            withConfiguration + "@p:" + parametersText.length.toString() + ":" + parametersText
        }
        // The provider reference travels in a carrier of ITS OWN, appended only when the
        // request names one, so that the fingerprint of every request that names none is
        // the fingerprint it had. The keys are sorted and distinct: the order a request
        // lists them in does not make it another request.
        val providerText = providers.configurationProvider?.let(::providerCanonicalText).orEmpty()
        val withProvider = if (providerText.isEmpty()) {
            withParameters
        } else {
            withParameters + "@c:" + providerText.length.toString() + ":" + providerText
        }
        // The credential provider travels in a carrier of its own as well, appended only when
        // the request names one: a start that asks the same run with another controller is
        // another request, and the fingerprint of every start that names none is unchanged.
        val withCredentials = providers.credentialProvider?.let {
            withProvider + "@k:" + it.length.toString() + ":" + it
        } ?: withProvider
        // The stash imports travel in a carrier of their own, in ORDER, appended only when
        // the request carries some: the same run with other stashes is another request, and
        // the fingerprint of every start that carries none is unchanged.
        val withStashes = if (providers.stashes.isEmpty()) {
            withCredentials
        } else {
            withCredentials + "@s:" + providers.stashes.joinToString("|") { it.length.toString() + ":" + it }
        }
        // The tool provider travels in a carrier of its own, appended only when the request
        // names one: a start that asks the same run with another controller is another
        // request, and the fingerprint of every start that names none is unchanged.
        val withTools = providers.toolProvider?.let {
            withStashes + "@t:" + it.length.toString() + ":" + it
        } ?: withStashes
        // The sensitive names travel in a carrier of their own, appended only when the
        // request declares some: the same values persisted under different names are
        // snapshots of different content, so they are different requests — and the
        // fingerprint of every start that declares none is unchanged. The names are
        // sorted and distinct: the order a request lists them in does not make it
        // another request. Only NAMES enter the fingerprint; the values they protect
        // are already covered by the parameters' own carrier above.
        val sensitiveText = sensitiveParameters.distinct().sorted()
            .joinToString("|") { it.length.toString() + ":" + it }
        val withSensitive = if (sensitiveText.isEmpty()) {
            withTools
        } else {
            withTools + "@x:" + sensitiveText.length.toString() + ":" + sensitiveText
        }
        return ServiceAuthorizations.digestOf(withSensitive)
    }

    /** The canonical text of [provider]: the name and the keys, length-prefixed. */
    private fun providerCanonicalText(provider: ServiceProviderReference): String =
        (listOf(provider.provider) + provider.keys.distinct().sorted())
            .joinToString("|") { it.length.toString() + ":" + it }

    /**
     * The key a client stores its starts under.
     *
     * The credential's digest and the client's own key, joined. The
     * join is the one that makes the key a key OF A CLIENT: two
     * clients that choose the same word are two different requests,
     * and a client that could read the run of another client would be
     * a hole in the boundary the credential draws.
     */
    fun registryKeyOf(credentialDigest: String, key: String): String =
        credentialDigest + ":" + key
}
