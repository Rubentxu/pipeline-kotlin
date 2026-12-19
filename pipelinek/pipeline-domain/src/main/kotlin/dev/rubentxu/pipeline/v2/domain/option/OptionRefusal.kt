package dev.rubentxu.pipeline.v2.domain.option

/**
 * Why the options of a parameter could not be resolved.
 *
 * ## What this is
 *
 * The TYPED answer of the resolution: a word that names the rule that broke and a detail
 * that says which case it was. The word is what a caller matches on and what the operator
 * reads; the detail names the provider, the dependency or the limit, and never the value
 * the run carried.
 *
 * ## Why the cases are not collapsed
 *
 * Because each one has a different remedy: register the provider, fix what the provider
 * answered, or carry the value the question depends on. A caller that cannot tell them
 * apart cannot act on the answer.
 */
sealed interface OptionRefusal {

    /** The word of the rule that broke. */
    val reason: String

    /** The sentence that says which case it was. */
    val detail: String

    /** The parameter whose options could not be resolved. */
    val parameter: String

    /**
     * The provider the declaration names is not one this run may ask.
     *
     * The provider is NOT called: an id nobody registered is refused before the provider is
     * looked for.
     */
    data class TheProviderIsNotAuthorized(
        override val parameter: String,
        val providerId: String,
    ) : OptionRefusal {
        override val reason: String = "the-option-provider-is-not-authorized"
        override val detail: String =
            "the options of the parameter '$parameter' come from the provider '$providerId', " +
                "and this run may not ask that provider"
    }

    /**
     * The provider could not answer, for the reason it named.
     *
     * [why] is the provider's own sentence; it names what it could not do and never a value
     * of the run.
     */
    data class TheProviderRefused(
        override val parameter: String,
        val providerId: String,
        val why: String,
    ) : OptionRefusal {
        override val reason: String = "the-option-provider-refused"
        override val detail: String =
            "the provider '$providerId' could not offer the options of the parameter " +
                "'$parameter': $why"
    }

    /**
     * The answer of the provider breaks a limit the contract states.
     *
     * [limit] names the limit that broke, and the answer is REFUSED and never trimmed: a
     * caller that received a trimmed answer would not know that it received a part.
     */
    data class TheOptionsAreNotBounded(
        override val parameter: String,
        val providerId: String,
        val limit: String,
    ) : OptionRefusal {
        override val reason: String = "the-options-are-not-bounded"
        override val detail: String =
            "the options the provider '$providerId' offered for the parameter '$parameter' " +
                "break a stated limit: $limit"
    }

    /**
     * The run carries no value for a dependency the question depends on.
     *
     * A question whose operand is missing has no answer, and the options are refused
     * instead of being asked with a value nobody carried.
     */
    data class TheDependencyIsMissing(
        override val parameter: String,
        val dependency: String,
    ) : OptionRefusal {
        override val reason: String = "the-option-dependency-is-missing"
        override val detail: String =
            "the options of the parameter '$parameter' depend on the parameter '$dependency', " +
                "and this run carries no value for it"
    }
}
