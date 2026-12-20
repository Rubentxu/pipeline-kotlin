package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.ResolvedOptions
import dev.rubentxu.pipeline.v2.domain.option.ResolvedParameterOptions

/**
 * The rules of a parameter whose texts come from a provider.
 *
 * ## What this is
 *
 * The checks a declaration with a provider needs, apart from the ones every declaration
 * needs: that its dependencies name parameters the declaration declares, that the options in
 * effect answer the run, and that the value the run carries is one of the options in effect.
 *
 * ## Why they live HERE and not in [RunInputs]
 *
 * Because [RunInputs] is the judge of the parameters of a run and it already carries every
 * rule of the channel; the rules of the OPTIONS are a topic of their own, and a file that
 * grows until it cannot be read is a file nobody reads. The judge calls these rules and
 * applies their refusal with the same vocabulary it applies every other one: there is ONE
 * judge of the parameters of a run and ONE vocabulary of refusals.
 */
object OptionParameters {

    /**
     * The EFFECTIVE values the options of a run are resolved for, by name.
     *
     * The effective values are the ones the run will carry: the value a caller delivered or
     * the value the declaration carries by default, and the value of a parameter whose
     * condition does not hold is not among them.
     *
     * They are published because the options of a parameter are resolved for them: a provider
     * is asked with the values the run carries and not with the ones a caller happened to
     * type, and a resolution made with the wrong values answers a run that is not this one.
     */
    fun effectiveValues(
        declaration: List<ParameterSpec>,
        raw: Map<String, String>,
    ): Map<String, String> = ConditionalResolution.resolve(declaration, raw).values

    /**
     * The refusal of a declaration whose option sources do not answer the declaration, or
     * null when they do.
     *
     * A source depends on other parameters of the same declaration, and a dependency that
     * names a parameter nobody declared is a question nobody can answer. A dependency that
     * expects a type the parameter does not declare is a question whose operands have
     * another shape than the one the provider would be asked with.
     */
    internal fun sourceRefusal(declaration: List<ParameterSpec>): RunInputsRefusal? {
        val declared = declaration.associateBy { it.name }
        for (spec in declaration) {
            val source = spec.options ?: continue
            for (dependency in source.dependencies) {
                if (dependency.parameter == spec.name) {
                    return RunInputsRefusal.TheDeclarationIsNotLegal(
                        "the options of the parameter '${spec.name}' depend on the " +
                            "parameter '${dependency.parameter}', which is the parameter " +
                            "itself",
                    )
                }
                val other = declared[dependency.parameter]
                    ?: return RunInputsRefusal.TheDeclarationIsNotLegal(
                        "the options of the parameter '${spec.name}' depend on the " +
                            "parameter '${dependency.parameter}', which the declaration " +
                            "does not declare",
                    )
                if (other.type != dependency.type) {
                    return RunInputsRefusal.TheDeclarationIsNotLegal(
                        "the options of the parameter '${spec.name}' depend on the " +
                            "parameter '${dependency.parameter}' as a " +
                            "'${dependency.type}', and it is declared as a " +
                            "'${other.type}'",
                    )
                }
            }
        }
        return null
    }

    /**
     * The refusal of a value that the options in effect do not answer, or null when they
     * do.
     *
     * A parameter that takes its texts from a provider is checked against the options that
     * are in effect for it, and the options are checked against the values of the run they
     * were resolved for: an answer that was given for other values is an answer this run
     * cannot use.
     *
     * The value itself is never echoed: the refusal names the parameter and the rule, and
     * the operator has to read the options to know what the parameter accepts.
     */
    internal fun refusal(
        declaration: List<ParameterSpec>,
        effective: Map<String, String>,
        options: ResolvedOptions,
    ): RunInputsRefusal? {
        for (spec in declaration) {
            val source = spec.options ?: continue
            val value = effective[spec.name] ?: continue
            val resolved = options.of(spec.name)
                ?: return RunInputsRefusal.TheOptionsWereNotResolved(
                    spec.name,
                    "no options in effect answer this declaration",
                )
            if (resolved.providerId != source.providerId) {
                return RunInputsRefusal.TheOptionsWereNotResolved(
                    spec.name,
                    "the options in effect were resolved by the provider " +
                        "'${resolved.providerId}'",
                )
            }
            val why = dependencyMismatch(source, resolved, effective)
            if (why != null) {
                return RunInputsRefusal.TheOptionsWereNotResolved(spec.name, why)
            }
            if (value !in resolved.values) {
                return RunInputsRefusal.TheOptionIsStale(spec.name)
            }
        }
        return null
    }

    /**
     * The reason the options in effect do not answer this run, or null when they do.
     *
     * The options were resolved for the values the run carries, and the run carries the
     * EFFECTIVE values: the value a caller delivered or the one the declaration carries by
     * default. A dependency whose value is not the one the options were resolved for means
     * the options answer another run.
     */
    private fun dependencyMismatch(
        source: ParameterOptionSource,
        resolved: ResolvedParameterOptions,
        effective: Map<String, String>,
    ): String? {
        for (dependency in source.dependencies) {
            val asked = resolved.dependencies
                .firstOrNull { it.parameter == dependency.parameter }
                ?: return "the options in effect were resolved without the dependency " +
                    "'${dependency.parameter}'"
            if (asked.type != dependency.type) {
                return "the options in effect were resolved with the dependency " +
                    "'${dependency.parameter}' read as a '${asked.type}'"
            }
            if (asked.value != effective[dependency.parameter]) {
                return "the options in effect were resolved for another value of the " +
                    "dependency '${dependency.parameter}'"
            }
        }
        return null
    }
}
