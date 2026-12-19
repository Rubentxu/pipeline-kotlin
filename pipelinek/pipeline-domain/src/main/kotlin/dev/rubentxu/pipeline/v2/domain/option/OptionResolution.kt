package dev.rubentxu.pipeline.v2.domain.option

/**
 * The outcome of resolving the options of the parameters that take them from a provider.
 *
 * The set is closed: the options are resolved for every parameter that declares a source, or
 * they are not resolved at all. A resolution that answered some of them and left the rest
 * unanswered would leave the run with two answers to the same question.
 */
sealed interface OptionResolution {

    /** The options in effect, by parameter. */
    data class Available(val options: ResolvedOptions) : OptionResolution

    /** The options could not be resolved, for the reason named. */
    data class Refused(val refusal: OptionRefusal) : OptionResolution
}

/**
 * The options in effect for the parameters of a run, by name.
 *
 * The options are in effect for ONE run: they were resolved for the values that run carries,
 * and the resolution is what says so. A consumer that reads them cannot tell for which
 * values they were resolved without reading [ResolvedParameterOptions.dependencies], and
 * that is why the dependencies travel with them.
 */
class ResolvedOptions private constructor(
    private val byParameter: Map<String, ResolvedParameterOptions>,
) {

    /**
     * The options in effect for [parameter], or null when none are.
     *
     * A null is the answer for a parameter that declares no source and for a parameter whose
     * options were not resolved, and the caller tells the two apart by the declaration.
     */
    fun of(parameter: String): ResolvedParameterOptions? = byParameter[parameter]

    /** The names of the parameters whose options are in effect. */
    val parameters: Set<String> get() = byParameter.keys

    /**
     * The ways the options in effect are built: the ones that carry no parameter at all and
     * the ones that carry the options of a run.
     */
    companion object {

        /** The options in effect for no parameter at all. */
        val EMPTY: ResolvedOptions = ResolvedOptions(emptyMap())

        /**
         * The options in effect of [entries].
         *
         * @throws IllegalArgumentException when two entries name the same parameter.
         */
        fun of(entries: List<ResolvedParameterOptions>): ResolvedOptions {
            val byParameter = LinkedHashMap<String, ResolvedParameterOptions>()
            for (entry in entries) {
                require(byParameter.put(entry.parameter, entry) == null) {
                    "two entries of the options in effect name the parameter '${entry.parameter}'"
                }
            }
            return ResolvedOptions(byParameter)
        }
    }
}

/**
 * The options in effect for one parameter, and the values of the dependencies they were
 * resolved for.
 *
 * The dependencies travel with the options because the options are an answer to a question:
 * an answer without its operands is an answer nobody can check, and a run whose operands
 * changed is a run the answer does not apply to.
 */
data class ResolvedParameterOptions(
    val parameter: String,
    val providerId: String,
    val dependencies: List<OptionDependencyValue>,
    val values: List<String>,
) {
    init {
        require(parameter.isNotBlank()) { "ResolvedParameterOptions.parameter must not be blank" }
        require(providerId.isNotBlank()) { "ResolvedParameterOptions.providerId must not be blank" }
    }
}
