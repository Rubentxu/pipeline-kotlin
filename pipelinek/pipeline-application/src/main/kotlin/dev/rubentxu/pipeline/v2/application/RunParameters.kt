package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironment
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome

/**
 * The parameters a run was started with, checked against the declaration the compilation
 * produced.
 *
 * ## Where the values come from
 *
 * From ONE of two places, and never from both: the `--param` options the operator wrote, or
 * the snapshot the service wrote for the child it launched. The snapshot is the way the
 * socket's values reach a run, and the options are the way a local operator delivers them.
 * A request that carries both is refused, because a run whose values came from two places
 * has no single answer to "what were the parameters of this run".
 *
 * ## Why the check happens HERE
 *
 * Because the declaration is a product of the COMPILATION, and the compilation is what
 * produces it: the run is the first moment at which the product knows what the script
 * declares, and it is the first moment at which a value can be checked against it.
 *
 * ## Why a refusal is the CLI's own
 *
 * Because a value that does not fit the declaration is an argument the product did not
 * understand, and the exit code of an argument that was not understood is 2 — the same code
 * the configuration's refusal uses.
 *
 * ## What the values are NOT
 *
 * They are not the environment of the steps, and they are not published in the run's own
 * facts. A pipeline reads them through the seam of [effective]: the values travel in the
 * run's own carrier and reach a step through its capability and through no other.
 */
internal object RunParameters {

    /**
     * The values the run was given, from the ONE place they may come from.
     *
     * They are the `--param` options the operator wrote, or the snapshot the service wrote for
     * the child it launched. A request that carries both is refused, because a run whose values
     * came from two places has no single answer to "what were the parameters of this run".
     *
     * ## Why it is read BEFORE the compilation
     *
     * Because the script builds its plan from these values while it is evaluated, and the
     * evaluation is the compilation. The SAME map is the one the run validates against the
     * declaration the compilation produces, so the plan and the admission of the run cannot be
     * built from two different readings of the run's own inputs.
     */
    fun delivered(config: CliFlags): Map<String, String> {
        val fromSnapshot = RunInputsReader.read(config.runInputsPath)
        val fromOptions = config.parameters
        if (fromSnapshot.isNotEmpty() && fromOptions.isNotEmpty()) {
            throw CommandRefused(
                CliExit.InvalidArgument(
                    message = "the run was given parameters twice: a snapshot and an option. " +
                        "The values of a run come from one place.",
                ),
            )
        }
        return if (fromSnapshot.isNotEmpty()) fromSnapshot else fromOptions
    }

    /**
     * The parameters of the run, or the refusal that there are none.
     *
     * The [declaration] is the one the compilation produced: the truth, and not the contract
     * a client may have carried.
     */
    fun of(config: CliFlags, declaration: List<ParameterSpec>): RunInputs =
        of(delivered(config), declaration)

    /**
     * The parameters of the run whose values were already read as [delivered].
     *
     * It is the same check [of] applies, over the map that was read once and shared with the
     * compilation that built the plan.
     */
    fun of(delivered: Map<String, String>, declaration: List<ParameterSpec>): RunInputs =
        when (val outcome = RunInputs.of(declaration, delivered)) {
            is RunInputsOutcome.Accepted -> outcome.inputs
            is RunInputsOutcome.Refused -> throw CommandRefused(
                CliExit.InvalidArgument(
                    message = "the parameters of the run are refused: ${outcome.refusal.reason} " +
                        "(${outcome.refusal.detail})",
                ),
            )
        }

    /**
     * The EFFECTIVE values of the parameters this run was started with.
     *
     * The value of every parameter the pipeline DECLARED: the one a caller delivered, or
     * the one the declaration carries when nothing was delivered. A compilation that
     * produced NO pipeline declares nothing, and a run whose script says nothing carries
     * no parameters at all.
     *
     * ## Where these values go
     *
     * Into the run's own carrier, and from there to the TWO views of the same value: the
     * typed read of a step through the capability of the run (`core.param`), and the
     * environment of the run — the base environment of the steps and the `env(name)` view of
     * the script's construction scopes — through the ONE projection of [ParameterEnvironment].
     * The export is validated HERE, once, for the command line and the service alike: an
     * effective value the environment cannot carry (a PATH anchor, a name the sandbox removes,
     * a NUL) is refused by name before the run starts — printed to the operator before the
     * refusal unwinds — and is never truncated or silently dropped.
     *
     * ## What it does not change
     *
     * The refusal of a value that does not fit the declaration: [of] still refuses it, and
     * the run still never starts with a value it could not accept.
     */
    fun effective(
        config: CliFlags,
        compiledPipeline: CompiledPipeline?,
    ): RunParameterValues = effective(delivered(config), compiledPipeline)

    /**
     * The effective values of the parameters this run was started with, for the values already
     * read as [delivered].
     *
     * The same map the compilation received, checked by the same [of] against the declaration
     * the compilation produced.
     */
    fun effective(
        delivered: Map<String, String>,
        compiledPipeline: CompiledPipeline?,
    ): RunParameterValues {
        val inputs = compiledPipeline?.let { of(delivered, it.parameters) }
            ?: return RunParameterValues.EMPTY
        val values = RunParameterValues.of(inputs.values)
        when (val exported = ParameterEnvironment.export(values)) {
            is ParameterEnvironmentOutcome.Accepted -> return values
            is ParameterEnvironmentOutcome.Refused -> {
                // The operator is told the refusal HERE, before the unwinding: the branch that
                // owns the run turns a CommandRefused into an exit code and prints nothing.
                val message = "the parameter '${exported.parameter}' cannot be exported to the " +
                    "environment of the run: ${exported.reason} (${exported.detail})"
                System.err.println("Error: $message")
                throw CommandRefused(CliExit.InvalidArgument(message = message))
            }
        }
    }
}
