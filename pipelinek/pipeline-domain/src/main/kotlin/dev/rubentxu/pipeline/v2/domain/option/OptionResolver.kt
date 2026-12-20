package dev.rubentxu.pipeline.v2.domain.option

import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The rules that turn a declaration into the options in effect.
 *
 * ## What this is
 *
 * The ONE way the options of a parameter are resolved: the provider the declaration names is
 * looked up in the registry, asked with the typed values of the dependencies, and its answer
 * is checked against the limits of the contract. A provider that is not registered is not
 * asked, and an answer that breaks a limit is refused and never trimmed.
 *
 * ## Why the limits are HERE and not in the provider
 *
 * Because a limit the provider does not know is a limit nobody keeps. The provider offers
 * what it knows; the contract says how much of it may be used, and the resolver is what
 * applies it.
 *
 * ## Why the resolution carries the dependencies
 *
 * Because the options are an answer to a question, and the answer belongs to the operands of
 * that question. The resolver records the values it asked with, so a consumer can tell
 * whether the options in effect answer the run they are about to admit.
 */
object OptionResolver {

    /** The largest number of texts a provider may answer with. */
    const val MAX_OPTIONS: Int = 32

    /** The largest number of characters one text may have. */
    const val MAX_VALUE_LENGTH: Int = 512

    /**
     * The options in effect for the parameters of [declaration] that declare a source,
     * resolved with the values [values] carries.
     *
     * The values are the EFFECTIVE values of the run — the one a caller delivered or the
     * one the declaration carries by default — because that is the value the question is
     * about.
     *
     * ## The order of the checks
     *
     * Whether the run CARRIES a value for the parameter is asked FIRST. A parameter the
     * run does not carry —an optional one nobody delivered, and an inactive one whose
     * condition does not hold, which the effective values never carry— is not about this
     * run at all: it is not authorized, not asked about and not refused, whatever provider
     * it names. The judge skips it too, and a run that does not carry a parameter must not
     * be refused for the provider that parameter names.
     *
     * For a parameter the run DOES carry, the AUTHORIZATION is asked before the provider:
     * a provider nobody registered is refused by name and is never called.
     *
     * ## What is not asked about
     *
     * A parameter the run carries no value for is not ASKED about, and a provider that
     * refused about a parameter this run does not carry must not refuse the run.
     *
     * Every failure is a refusal and never an exception: an id nobody registered, a
     * dependency the run carries no value for, an answer that breaks a limit and a provider
     * that refused are four different words, and a caller that cannot tell them apart
     * cannot act on the answer.
     */
    fun resolveAll(
        declaration: List<ParameterSpec>,
        values: Map<String, String>,
        registry: OptionProviderRegistry,
    ): OptionResolution {
        val resolved = ArrayList<ResolvedParameterOptions>()
        for (spec in declaration) {
            val source = spec.options ?: continue
            if (!values.containsKey(spec.name)) continue
            val provider = registry.providerOf(source.providerId)
                ?: return OptionResolution.Refused(
                    OptionRefusal.TheProviderIsNotAuthorized(spec.name, source.providerId),
                )
            val dependencies = ArrayList<OptionDependencyValue>()
            for (dependency in source.dependencies) {
                val value = values[dependency.parameter]
                    ?: return OptionResolution.Refused(
                        OptionRefusal.TheDependencyIsMissing(spec.name, dependency.parameter),
                    )
                dependencies += OptionDependencyValue(dependency.parameter, dependency.type, value)
            }
            when (val answer = provider.options(spec.name, dependencies)) {
                is OptionAnswer.Refused -> return OptionResolution.Refused(answer.refusal)
                is OptionAnswer.Offered -> {
                    val limit = limitBroken(answer.values)
                    if (limit != null) {
                        return OptionResolution.Refused(
                            OptionRefusal.TheOptionsAreNotBounded(
                                spec.name,
                                source.providerId,
                                limit,
                            ),
                        )
                    }
                    resolved += ResolvedParameterOptions(
                        parameter = spec.name,
                        providerId = source.providerId,
                        dependencies = dependencies,
                        values = answer.values,
                    )
                }
            }
        }
        return OptionResolution.Available(ResolvedOptions.of(resolved))
    }

    /**
     * The limit [values] break, or null when they break none.
     *
     * The answer is refused and never trimmed: a caller that received a trimmed answer
     * would not know that it received a part, and would offer a set the provider never
     * offered.
     */
    private fun limitBroken(values: List<String>): String? {
        if (values.size > MAX_OPTIONS) {
            return "at most $MAX_OPTIONS options"
        }
        for (value in values) {
            if (value.isBlank()) {
                return "no blank option"
            }
            if (value.codePointCount(0, value.length) > MAX_VALUE_LENGTH) {
                return "at most $MAX_VALUE_LENGTH characters per option"
            }
        }
        return null
    }
}
