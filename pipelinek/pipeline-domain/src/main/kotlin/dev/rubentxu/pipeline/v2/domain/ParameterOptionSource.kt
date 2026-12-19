package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.Serializable

/**
 * Where a parameter takes the texts it accepts from: an authorized provider, and the
 * dependencies whose values decide which texts the provider offers.
 *
 * ## What this is
 *
 * A REFERENCE and not a set of texts. The declaration names the provider and the
 * dependencies; the texts the provider offers are a fact of the moment they were asked for,
 * and they are resolved when a run is admitted and not when the declaration is compiled. A
 * declaration that carried the texts would freeze one answer of a provider into a contract,
 * and the contract would be stale the moment the provider answered differently.
 *
 * ## Why the dependencies are TYPED
 *
 * Because a provider answers a question about other values, and a question whose operands
 * have no declared type cannot be answered the same way twice. Every dependency names a
 * parameter of the declaration and the type that parameter declares, so the provider is
 * asked with values it can read and a reader of the declaration can tell what the question
 * was.
 *
 * ## What it does NOT carry
 *
 * No value, no credential and no path. The source says which provider answers and what the
 * question depends on; the values arrive with the run.
 */
@Serializable
data class ParameterOptionSource(
    val providerId: String,
    val dependencies: List<OptionDependency> = emptyList(),
) {
    init {
        require(providerId.isNotBlank()) {
            "ParameterOptionSource.providerId must not be blank"
        }
    }

    /**
     * The canonical text of this source, used to name a declaration by digest.
     *
     * The provider comes first and every text is prefixed with its length in UTF-8 bytes, so
     * two sources that differ in anything — the provider, a dependency, the order of the
     * dependencies — never share the text.
     */
    fun canonicalText(): String = buildString {
        appendField(providerId)
        append(';').append(dependencies.size).append(';')
        for (dependency in dependencies) {
            appendField(dependency.parameter)
            appendField(dependency.type)
        }
    }

    private fun StringBuilder.appendField(text: String) {
        append(text.toByteArray(Charsets.UTF_8).size).append(':').append(text)
    }
}

/**
 * One dependency of an option source: the parameter whose value decides which texts the
 * provider offers, and the type that parameter declares.
 *
 * The name and the type must not be blank: a dependency nobody can name is a dependency
 * nobody can resolve, and a dependency with no type is a question whose operands have no
 * shape.
 */
@Serializable
data class OptionDependency(
    val parameter: String,
    val type: String,
) {
    init {
        require(parameter.isNotBlank()) { "OptionDependency.parameter must not be blank" }
        require(type.isNotBlank()) { "OptionDependency.type must not be blank" }
    }
}
