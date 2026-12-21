package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import dev.rubentxu.pipeline.v2.domain.option.OptionResolution
import dev.rubentxu.pipeline.v2.domain.option.OptionResolver
import dev.rubentxu.pipeline.v2.domain.option.ResolvedOptions
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.dsl.OptionParameters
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
     * came from two places has no single answer to "what were the parameters of this run". The
     * refusal is printed where it is decided, like every other refusal of the parameters of a
     * run.
     *
     * ## Why it is read BEFORE the compilation
     *
     * Because the script builds its plan from these values while it is evaluated, and the
     * evaluation is the compilation. The SAME map is the one the run validates against the
     * declaration the compilation produces, so the plan and the admission of the run cannot be
     * built from two different readings of the run's own inputs.
     */
    fun delivered(config: CliFlags): Map<String, String> {
        // The values an interactive session produced are the values of the run, and they
        // were read ONCE: the session read the snapshot, asked the operator, and joined
        // the answers to them. Reading the snapshot again here would read it a second time
        // and could answer with a different set.
        config.interactiveParameters?.let { return it }
        val fromSnapshot = RunInputsReader.read(config.runInputsPath)
        val fromOptions = config.parameters
        if (fromSnapshot.isNotEmpty() && fromOptions.isNotEmpty()) {
            ParameterRefusal.fromTwoPlaces()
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
     * compilation that built the plan, resolved against the registry the composition of this
     * build authorizes ([OptionProviderComposition.authorized]) —the one registry every
     * startup path of this build resolves against, durable and volatile alike.
     *
     * A value the declaration does not accept is REFUSED where it is decided: the refusal is
     * printed by [ParameterRefusal] — with the name of the parameter and the word of the rule
     * that broke, and without the value the caller delivered — and it unwinds as a
     * [CommandRefused] that the branch owning the run turns into its exit code.
     */
    fun of(delivered: Map<String, String>, declaration: List<ParameterSpec>): RunInputs =
        of(delivered, declaration, OptionProviderComposition.authorized())

    /**
     * The parameters of the run whose values were already read as [delivered], checked
     * against the options the [registry] may resolve.
     *
     * The options are resolved BEFORE the admission and not during it: the admission checks
     * the values against the options that are in effect, and the options that are in effect
     * are the ones a provider answered for the values this run carries.
     */
    fun of(
        delivered: Map<String, String>,
        declaration: List<ParameterSpec>,
        registry: OptionProviderRegistry,
    ): RunInputs {
        val options = resolveOptions(declaration, delivered, registry)
        return when (val outcome = RunInputs.of(declaration, delivered, options)) {
            is RunInputsOutcome.Accepted -> outcome.inputs
            is RunInputsOutcome.Refused -> ParameterRefusal.againstDeclaration(outcome.refusal)
        }
    }

    /**
     * The options in effect for the parameters of [declaration] that take them from a
     * provider.
     *
     * The LOCAL rules are judged first, and a refusal of them is named here before any
     * provider is asked: a value of the wrong type, a name nobody declared, an invalid
     * dependency, a delivered inactive parameter or a missing obligation are refusals the
     * run's own values already decide, and asking a provider about them would spend an
     * external question on a run that is already refused. Only values the local rules let
     * through are asked about, with the EFFECTIVE values of the run — the value a caller
     * delivered or the one the declaration carries by default — because that is the value
     * the question is about. A provider that is not authorized, a provider that refused
     * and an answer that breaks a limit are refused by name, and the refusal is printed
     * here, where the refusal of the parameters of a run is printed.
     */
    private fun resolveOptions(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
        registry: OptionProviderRegistry,
    ): ResolvedOptions {
        RunInputs.localRefusal(declaration, delivered)?.let { refusal ->
            ParameterRefusal.againstDeclaration(refusal)
        }
        val effective = OptionParameters.effectiveValues(declaration, delivered)
        return when (val resolution = OptionResolver.resolveAll(declaration, effective, registry)) {
            is OptionResolution.Available -> resolution.options
            is OptionResolution.Refused -> ParameterRefusal.againstOptions(resolution.refusal)
        }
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
        return exported(RunParameterValues.of(inputs.values))
    }

    /**
     * The effective values of a run that is RESUMED, from the values it was started with.
     *
     * The recorded values were admitted when the run started, against the options in
     * effect at that moment, and the plan of the run was built from them. A resume is
     * therefore checked against the LOCAL rules only — declaration, names, activation,
     * obligation, types and constraints — and no provider is asked: reevaluating a
     * mutable catalog could refuse a run that already exists and has already executed,
     * because an option it carries was withdrawn since it started. A fresh run decides
     * its membership in the catalog at admission ([of]); a resumed run keeps the
     * admission it was started with.
     */
    fun effectiveRecorded(
        delivered: Map<String, String>,
        compiledPipeline: CompiledPipeline?,
    ): RunParameterValues {
        val declaration = compiledPipeline?.parameters ?: return RunParameterValues.EMPTY
        RunInputs.localRefusal(declaration, delivered)?.let { refusal ->
            ParameterRefusal.againstDeclaration(refusal)
        }
        val values = RunParameterValues.of(OptionParameters.effectiveValues(declaration, delivered))
        return exported(values)
    }

    /** The [values] once the export to the environment of the run has accepted them. */
    private fun exported(values: RunParameterValues): RunParameterValues =
        when (val exported = ParameterEnvironment.export(values)) {
            is ParameterEnvironmentOutcome.Accepted -> values
            is ParameterEnvironmentOutcome.Refused ->
                // The operator is told the refusal HERE, before the unwinding: the branch that
                // owns the run turns a CommandRefused into an exit code and prints nothing.
                ParameterRefusal.againstEnvironment(exported)
        }
}
