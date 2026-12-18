package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.ClientInputRules
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.EnvModel
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.SandboxEnvDenyList

/**
 * What the export of the parameters of a run turned out to be.
 *
 * Two shapes, and a caller has to act on both: the effective parameters are exported whole, or
 * one of them cannot be carried by the environment of the steps and the refusal NAMES it.
 */
sealed interface ParameterEnvironmentOutcome {

    /** The exported environment, by variable name, in the canonical order (sorted by name). */
    data class Accepted(val environment: Map<String, String>) : ParameterEnvironmentOutcome

    /**
     * The parameter [parameter] cannot be exported, and [detail] says why.
     *
     * The refusal NAMES the parameter and never repeats its value: the value is the caller's own
     * text, and a refusal that echoed it would publish it to whoever reads the refusal.
     */
    data class Refused(
        val parameter: String,
        val reason: String,
        val detail: String,
    ) : ParameterEnvironmentOutcome
}

/**
 * The ONE projection from the EFFECTIVE parameters of a run to the environment of its steps.
 *
 * ## What it is
 *
 * The Jenkins-parity export: every parameter the pipeline DECLARED that carries an effective
 * value — the one a caller delivered, or the default of the declaration — is exported as an
 * environment variable with the same name and the canonical text of its value (`true`/`false`
 * for a boolean, the chosen text for a choice, the text itself for a string). The map is the
 * one [RunParameterValues] carries, in sorted-by-name order so the same input always produces
 * the same result.
 *
 * It is defined HERE, once, and both the command line and the service reach it through the
 * SAME runtime: both worlds build [RunPolicy.parameters] from the run's effective values and
 * both derive the base environment of their steps with
 * [dev.rubentxu.pipeline.v2.runtime.durable.canonicalShellOptions]. There is no second copy
 * that could drift.
 *
 * ## Precedence
 *
 * The exported parameter sits ABOVE the run's configuration channel and BELOW the script's own
 * scopes: [compose] lays the exported value over the configuration of the run, so a declared
 * parameter is never overwritten by a loose environment value of the same name (the
 * configuration loses the collision), and the stage/pipeline `environment { }` and the
 * `withEnv` scope are composed on top of that base by the runtime, so they win by scope.
 *
 * ## Policy: no silent truncation, explicit refusals
 *
 * Names and values are exported WHOLE. No length cap and no entry cap is applied here: the
 * limits of [RunConfiguration] bound the untrusted client configuration channel, not the
 * script's own declared signature. The only refusals are the ones the environment itself
 * cannot carry, and each one NAMES the parameter:
 *
 *  - a name that is not a legal variable name or begins with a reserved prefix (`PIPELINE_`,
 *    `PIPELINEK_`, `DURABLE_SH_`): declared parameters already fail those rules in
 *    [dev.rubentxu.pipeline.v2.dsl.RunInputs.declarationRefusal]; the projection re-checks them
 *    so the export cannot disagree with the declaration or with the configuration channel;
 *  - a PATH anchor (`JAVA_HOME`, `M2_HOME`, `PATH`): the launcher owns those names to build
 *    the PATH of a step, the same rule [RunConfiguration] applies to a configuration entry;
 *  - a name the sandbox removes from a step's environment ([SandboxEnvDenyList]): exporting it
 *    would promise a variable the step would never see;
 *  - a value carrying a NUL: the launcher cannot hand it to a process
 *    ([EnvModel.isValueSafeForProcessBuilder]).
 *
 * A parameter that is ABSENT (optional, no default, not delivered) has no entry in
 * [RunParameterValues] and is therefore exported nowhere — the variable does not exist. A
 * parameter delivered as the empty text is exported as the empty text: a defined variable with
 * an empty value, not an absent one.
 */
object ParameterEnvironment {

    /**
     * The environment of [parameters], or the refusal that names the first parameter that
     * cannot be exported.
     *
     * The order of the checks is by sorted parameter name, so a given set of effective values
     * always answers the same refusal and the same environment.
     */
    fun export(parameters: RunParameterValues): ParameterEnvironmentOutcome {
        val ordered = LinkedHashMap<String, String>()
        for ((name, value) in parameters.values.entries.sortedBy { it.key }) {
            refusalOf(name, value)?.let { return it }
            ordered[name] = value
        }
        return ParameterEnvironmentOutcome.Accepted(ordered)
    }

    /**
     * The base environment of a run's steps: [configuration] with the exported [environment]
     * laid over it.
     *
     * The exported parameter wins a name collision with the configuration channel, because a
     * declared parameter is never overwritten by another value; the stage/pipeline
     * `environment { }` and the `withEnv` scope are composed on top of this base by the
     * runtime and therefore still win by scope.
     */
    fun compose(
        configuration: Map<String, SecretHandle>,
        environment: Map<String, String>,
    ): Map<String, SecretHandle> =
        configuration + environment.mapValues { (_, value) -> SecretHandle.plain(value) }

    /** The refusal of [name] carrying [value], or null when the pair is exportable. */
    private fun refusalOf(name: String, value: String): ParameterEnvironmentOutcome.Refused? {
        if (!ClientInputRules.NAME_PATTERN.matches(name)) {
            return ParameterEnvironmentOutcome.Refused(
                parameter = name,
                reason = "the-parameter-name-is-not-legal",
                detail = "the name must match [A-Za-z_][A-Za-z0-9_]*",
            )
        }
        for (prefix in ClientInputRules.RESERVED_PREFIXES) {
            if (name.startsWith(prefix)) {
                return ParameterEnvironmentOutcome.Refused(
                    parameter = name,
                    reason = "the-parameter-name-is-reserved",
                    detail = "the name may not begin with a reserved prefix ($prefix)",
                )
            }
        }
        if (name in RunConfiguration.PATH_ANCHORS) {
            return ParameterEnvironmentOutcome.Refused(
                parameter = name,
                reason = "the-parameter-name-is-a-path-anchor",
                detail = "JAVA_HOME, M2_HOME and PATH are the launcher's own names for the PATH " +
                    "of a step",
            )
        }
        if (SandboxEnvDenyList.denies(name)) {
            return ParameterEnvironmentOutcome.Refused(
                parameter = name,
                reason = "the-parameter-name-is-denied",
                detail = "the sandbox removes this name from the environment of a step",
            )
        }
        if (!EnvModel.isValueSafeForProcessBuilder(value)) {
            return ParameterEnvironmentOutcome.Refused(
                parameter = name,
                reason = "the-parameter-value-has-a-nul",
                detail = "a value carrying a NUL cannot be handed to a process",
            )
        }
        return null
    }
}
