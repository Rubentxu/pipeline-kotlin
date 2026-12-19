package dev.rubentxu.pipeline.v2.domain.option

/**
 * The providers a run may ask, by id: the AUTHORIZATION of the option providers.
 *
 * ## What this is
 *
 * The closed set of the providers this product may ask, and the only way a provider becomes
 * askable: it is registered here. A declaration that names an id this registry does not
 * carry is refused before the provider is looked for, and a provider that is not registered
 * is never called. The registry is therefore a WHITELIST and not a convention.
 *
 * ## Why it is built explicitly
 *
 * Because a set of providers that grows by discovery is a set nobody approved. The registry
 * is built by the composition of the product, out of the providers the deployment installed,
 * and it refuses two providers that claim the same id: an id that answers two ways is an id
 * nobody can trust.
 */
class OptionProviderRegistry private constructor(
    private val providers: Map<String, OptionProvider>,
) {

    /**
     * The provider that answers for [providerId], or null when none is registered for it.
     *
     * A null is the answer for an id nobody registered, and the caller refuses the request
     * instead of looking further: there is no provider to find.
     */
    fun providerOf(providerId: String): OptionProvider? = providers[providerId]

    /** The ids this registry authorizes. */
    val authorizedIds: Set<String> get() = providers.keys

    /**
     * The ways the registry is built: the one that authorizes no provider at all and the
     * one that authorizes the providers it is given.
     */
    companion object {

        /** The registry that authorizes no provider at all. */
        val EMPTY: OptionProviderRegistry = OptionProviderRegistry(emptyMap())

        /**
         * The registry of [providers].
         *
         * @throws IllegalArgumentException when two providers claim the same id, or when a
         *   provider claims an id nobody can name.
         */
        fun of(vararg providers: OptionProvider): OptionProviderRegistry {
            val byId = LinkedHashMap<String, OptionProvider>()
            for (provider in providers) {
                val id = provider.providerId
                require(id.isNotBlank()) { "an option provider must claim a non-blank id" }
                require(byId.put(id, provider) == null) {
                    "two option providers claim the id '$id'"
                }
            }
            return OptionProviderRegistry(byId)
        }
    }
}
