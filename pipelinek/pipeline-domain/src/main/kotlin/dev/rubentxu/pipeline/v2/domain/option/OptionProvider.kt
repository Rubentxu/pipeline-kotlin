package dev.rubentxu.pipeline.v2.domain.option

/**
 * The port that offers the texts a parameter accepts.
 *
 * ## What this is
 *
 * The ONE SPI of the options of a parameter: a provider is asked which texts a parameter
 * accepts, and it answers with the texts or with the reason it cannot answer. A provider
 * that is not registered is never asked, so the set of providers that may answer is the set
 * the product authorized — see [OptionProviderRegistry].
 *
 * ## What the provider is asked
 *
 * The name of the parameter and the values of the dependencies the declaration states, each
 * with the type it was read as. The provider is asked a QUESTION and not given a run: it
 * never sees the values of the parameters the question does not depend on, and it never sees
 * a credential the run carries.
 *
 * ## What the provider answers
 *
 * The texts it offers, or the refusal that names why it cannot answer. An answer that breaks
 * the limits of the contract is refused by the resolver and not by the provider — see
 * [OptionResolver].
 */
interface OptionProvider {

    /**
     * The id this provider answers for.
     *
     * The id is what a declaration names, and it must not be blank: an id nobody can name
     * is an id nobody can ask.
     */
    val providerId: String

    /**
     * The texts the provider offers for [parameter], given the values of [dependencies].
     *
     * The answer is the provider's own: it may refuse, and it may offer texts this product
     * refuses to use. The resolver is what decides whether the answer may be used.
     */
    fun options(parameter: String, dependencies: List<OptionDependencyValue>): OptionAnswer
}

/**
 * The value of one dependency, with the type it was read as.
 *
 * The name and the type must not be blank: a dependency nobody can name is a dependency
 * nobody can resolve, and a value with no type is a value a provider cannot read.
 */
data class OptionDependencyValue(
    val parameter: String,
    val type: String,
    val value: String,
) {
    init {
        require(parameter.isNotBlank()) { "OptionDependencyValue.parameter must not be blank" }
        require(type.isNotBlank()) { "OptionDependencyValue.type must not be blank" }
    }
}

/**
 * What a provider answers when it is asked for the texts a parameter accepts.
 *
 * The set is closed: a provider either offers texts or names why it cannot, and there is no
 * third answer in which the texts are offered partly.
 */
sealed interface OptionAnswer {

    /**
     * The texts the provider offers.
     *
     * The texts are the provider's own; the resolver is what checks them against the limits
     * of the contract and refuses the ones that break them.
     */
    data class Offered(val values: List<String>) : OptionAnswer

    /** The provider could not answer, for the reason named. */
    data class Refused(val refusal: OptionRefusal) : OptionAnswer
}
