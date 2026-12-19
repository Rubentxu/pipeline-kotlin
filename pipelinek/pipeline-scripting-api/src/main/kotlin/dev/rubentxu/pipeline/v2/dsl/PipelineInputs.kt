package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.RuntimeConfig

/**
 * The values a run was GIVEN, carried into the building of its plan.
 *
 * ## What it is
 *
 * The delivered values of one run — the `--param` options an operator wrote, or the snapshot
 * the service wrote for its child — together with the entry point a script calls to build
 * its plan from them: [pipeline].
 *
 * ## Why the values arrive through a RECEIVER
 *
 * Because the plan is built while the script runs, and the values have to be there at that
 * moment without being read from the process: a process has ONE environment, and a run has
 * ITS OWN values. The host that evaluates a `.pipeline.kts` provides one instance of this
 * type as an implicit receiver of the script, so the script's `pipeline { }` call is this
 * type's [pipeline] and not a call that had to look elsewhere. Two runs in the same process
 * build their plans from their own values, and a resumed run builds it from the values its
 * own invocation delivered.
 *
 * ## What it does NOT carry
 *
 * The DECLARATION: a parameter is what the script declares, and the declaration is discovered
 * from the same script that reads it. This carrier holds what was delivered and nothing else;
 * the declaration's types, defaults and absence are applied by the reading scopes
 * ([PipelineScope.paramValue], [StagesScope.paramValue] and [StageScopeCore.paramValue]).
 */
class PipelineInputs private constructor(
    /**
     * The values the run was given, by parameter name.
     *
     * Copied so that a caller that keeps a reference cannot change what a plan reads. Only
     * the DELIVERED values are here: the defaults of the declaration are applied by the read.
     */
    internal val values: Map<String, String>,
) {

    /**
     * Builds the plan of a pipeline whose `pipeline { }` block reads these values.
     *
     * The block is the same one the top-level [pipeline] accepts, and the plan it produces is
     * the same [PipelineSpec]: the only difference is where [PipelineScope.paramValue] and
     * [StageScope.paramValue] find the delivered values.
     *
     * @param block the declaration of the pipeline, written with [PipelineScope]
     */
    fun pipeline(block: PipelineScope.() -> Unit): PipelineSpec =
        buildPipeline(currentRuntimeConfig(), this, block)

    /**
     * The same as [pipeline], with an explicit [RuntimeConfig] for the DSL's environment
     * answers.
     *
     * @param runtimeConfig where `env(name)` and the platform helpers answer from
     * @param block the declaration of the pipeline, written with [PipelineScope]
     */
    fun pipeline(runtimeConfig: RuntimeConfig, block: PipelineScope.() -> Unit): PipelineSpec =
        buildPipeline(runtimeConfig, this, block)

    /**
     * The shape of these inputs, without the values.
     *
     * The values are the caller's own text, and a line that carried them would publish them
     * to whoever reads the log.
     */
    override fun toString(): String = "PipelineInputs(${values.size} values)"

    /**
     * The ways to obtain the inputs of a run: the empty set, and the set of the values a run
     * delivered.
     */
    companion object {

        /** The inputs of a run that was given no value. */
        val EMPTY: PipelineInputs = PipelineInputs(emptyMap())

        /**
         * The inputs of [values], copied so that the caller cannot change them afterwards.
         *
         * The map is the DELIVERED values and never the declaration's defaults: whether a
         * parameter was delivered is a different fact from whether it carries a value, and
         * only the first one belongs to the run.
         */
        fun of(values: Map<String, String>): PipelineInputs =
            if (values.isEmpty()) EMPTY else PipelineInputs(values.toMap())
    }
}

/**
 * The read a construction scope offers over the delivered values of a run.
 *
 * It is the bridge between the two facts a read needs and neither of which owns the other:
 * the DECLARATION the script has written so far, read through [declaration] at the moment of
 * the read, and the values the run was given, which come from [PipelineInputs]. The rules that
 * resolve the effective value — delivered over default, absence apart from the empty text,
 * boolean and choice checked against the declaration — live in [RunInputs], so the read and
 * the admission of the run cannot disagree about what a declaration means.
 *
 * It is a deferred declaration and not a snapshot because a read happens while the plan is
 * built: the declaration the script wrote before the read is the one that answers, and a
 * parameter written after the read is not declared yet.
 */
internal class ParameterReader(
    private val declaration: () -> List<ParameterSpec>,
    private val delivered: Map<String, String>,
) {

    /** The typed value of [name], or the refusal that names what the declaration says. */
    fun value(name: String): ParameterValue =
        RunInputs.effectiveValue(declaration(), delivered, name)

    /**
     * The text of the declared parameter [name] as the environment view answers it, or null when
     * [name] is not a declared parameter or is ABSENT.
     *
     * It answers the canonical text the export of the run writes into the environment of its
     * steps — the delivered value, or the default of the declaration — and it applies the SAME
     * rule [value] applies, so a declared parameter that does not fit its type is refused here
     * too. A name the declaration does not declare is not this reader's to answer: null lets the
     * scope fall through to the next layer (the process environment).
     */
    fun environmentValue(name: String): String? {
        if (declaration().none { it.name == name }) return null
        return when (val effective = value(name)) {
            is ParameterValue.Text -> effective.value
            is ParameterValue.Choice -> effective.value
            is ParameterValue.Flag -> effective.value.toString()
            ParameterValue.Absent -> null
            ParameterValue.Inactive -> null
        }
    }

    companion object {
        /** The reader of a scope that was never handed the values of a run. */
        val EMPTY: ParameterReader = ParameterReader({ emptyList() }, emptyMap())
    }
}
