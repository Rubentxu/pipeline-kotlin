package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.RuntimeConfig
import dev.rubentxu.pipeline.v2.domain.StageDirective

/**
 * The facts one stage scope collected while its block ran.
 *
 * ## Why absent and empty stay apart here
 *
 * [environment] is what the stage declared, or `null` when it declared
 * nothing: the first leaves the variables to the context the assembly
 * applies later, and the second is a declaration of an empty set. The same
 * distinction holds for [options]: `null` means the stage opened no
 * `options { }` block, and an [OptionsSpec] with no timeout means it opened
 * one and declared no deadline. A stage that declares no `post` carries the
 * empty declaration, which is the plan's own default for that field.
 */
internal data class DeclaredStage(
    val name: String,
    val steps: List<StepSpec>,
    val options: OptionsSpec?,
    val environment: Map<String, String>?,
    val directives: List<StageDirective>,
    val post: PostConditionSpec,
)

/**
 * The owner of the assembly of stages from their declarations and context.
 *
 * A declaration is a `stage("name") { }` block an author wrote inside a
 * `stages { }` block; the context is what that block was handed when it
 * opened: the runtime configuration its reads answer from, the variables
 * the pipeline had declared at that moment, and the reader of the values
 * the run was given. This object turns each declaration, in the context it
 * was declared in, into a builder, and the builders into the [StageSpec]s
 * of the plan. The scopes perform the effects — they open each block and
 * collect what it declares — so a second copy of the assembly cannot grow
 * beside this one.
 *
 * ## Why the context is read twice, and once only in each place
 *
 * A read inside a stage happens while the plan is built, so it sees the
 * variables the pipeline had declared when its `stages { }` block opened.
 * The variables themselves reach every stage either way: they are applied
 * here, at assembly, through [DeclaredVariables] — the one rule the read
 * inside a stage follows — so a declaration written after the `stages { }`
 * block still reaches the plan, and the two views cannot disagree about
 * which declaration wins. Each stage runs with a fresh scope, so the
 * options, the variables and the steps one stage declares cannot reach
 * the sibling that follows it: order is the written order, and a timeout
 * stays with the stage that declared it.
 *
 * ## Why the capture carries only what the stage declares
 *
 * The builder holds the name, the steps, the options, the variables, the
 * directives and the `post` of its own stage, and nothing of the pipeline.
 * The pipeline's variables are applied once, in [specs]: applying them in
 * the capture as well would make the plan the result of two merges, and a
 * merge broken in one of them would leave the plan untouched — the mistake
 * would be invisible to every row that measures it.
 */
internal object StageAssembly {

    /**
     * The builder for the stage [name] the [block] declares in [context][runtimeConfig].
     *
     * The scope is fresh for this stage, wired with [pipelineEnvironment] as
     * the read view of the pipeline's variables and with [parameterReader]
     * as the read of the delivered values, and the block runs on it. The
     * stage is then refused while it is still being built when it produced
     * a carrier nobody consumed, so such a stage can never reach step
     * admission, event emission or a process.
     *
     * @param runtimeConfig where the stage's synchronous reads answer from
     * @param pipelineEnvironment the variables the pipeline had declared when the stage opened
     * @param parameterReader the read of the values the run was given
     * @param name the name the declaration spells for the stage
     * @param block the declaration, written with [StageScope]
     */
    fun declare(
        runtimeConfig: RuntimeConfig,
        pipelineEnvironment: EnvironmentSpec?,
        parameterReader: ParameterReader,
        name: String,
        block: StageScope.() -> Unit,
    ): StageBuilder {
        val scope = StageScope(name, runtimeConfig)
        scope.pipelineEnvironment = pipelineEnvironment
        scope.parameterReader = parameterReader
        scope.block()
        scope.rejectUnconsumedCarriers()
        return capture(scope)
    }

    /** The builder [scope] collected: what this stage declares, and nothing else. */
    fun capture(scope: StageScope): StageBuilder = capture(scope.declaration())

    /**
     * The builder for one [declaration]: its name, steps, options, variables,
     * directives and `post`, exactly as the stage declared them.
     */
    fun capture(declaration: DeclaredStage): StageBuilder =
        StageBuilder(
            declaration.name,
            declaration.steps,
            declaration.options,
            declaration.environment,
            declaration.directives,
            declaration.post,
        )

    /**
     * The [StageSpec] one [declaration] assembles into under [pipelineEnvironment].
     *
     * The stage keeps its own steps, options, directives and `post` exactly
     * as declared — so a timeout stays with the stage that declared it — and
     * it runs with the variables of the pipeline under its own, name by
     * name, through [DeclaredVariables]: a stage that declares a name keeps
     * its own value for it, and a stage that declares none, or declares an
     * empty set, inherits the pipeline's for the names it does not declare.
     *
     * @param declaration the builder the declaration collected
     * @param pipelineEnvironment the variables the pipeline declares, or null when it declares none
     */
    fun spec(declaration: StageBuilder, pipelineEnvironment: EnvironmentSpec?): StageSpec {
        val stage = declaration.build()
        return stage.copy(
            environment = DeclaredVariables.merged(pipelineEnvironment?.values, stage.environment),
        )
    }

    /**
     * The stages the [declarations] assemble into, in the order they were written.
     *
     * @param declarations the builders the declaration collected, in written order
     * @param pipelineEnvironment the variables the pipeline declares, or null when it declares none
     */
    fun specs(
        declarations: List<StageBuilder>,
        pipelineEnvironment: EnvironmentSpec?,
    ): List<StageSpec> = declarations.map { spec(it, pipelineEnvironment) }
}

/**
 * Builder for a stage, capturing its name, steps, options, environment, and
 * declared directives.
*/
class StageBuilder(
    private val name: String,
    private val steps: List<StepSpec>,
    private val options: OptionsSpec? = null,
    private val environment: Map<String, String>? = null,
    private val directives: List<StageDirective> = emptyList(),
    private val post: PostConditionSpec = PostConditionSpec(),
) {
    fun build(): StageSpec = StageSpec(name, steps, options, environment, directives, post)
}
