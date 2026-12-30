package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FormDescriptor
import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The owner of the assembly of a pipeline plan from the facts a declaration collected.
 *
 * [PipelineScope] collects the declaration while the script runs and performs the
 * effects — it opens each block and stores what the block answered. This object
 * decides what those collected facts become: in which order the stages enter the
 * plan, which variables each stage runs with, and whether the presentation the
 * pipeline declares can be honoured against the parameters it declares. The
 * caller performs the effect, so a second copy of the assembly cannot grow
 * beside this one.
 *
 * ## Why the order is the written order
 *
 * The stages enter the plan in the order their builders were collected, and the
 * `post` conditions enter it exactly as they were declared: the assembly neither
 * reorders a stage nor rewrites a condition, because the order an author wrote
 * is the order a reader of the plan expects to find back.
 *
 * ## Why absent and empty stay apart
 *
 * A pipeline that declares no variables carries no environment, and a pipeline
 * that declares an empty set carries that set: `null` and the empty map are two
 * different statements, and the assembly keeps them apart on the plan and on
 * every stage. The same distinction decides what a stage inherits: the
 * variables of the pipeline are the default of a stage, name by name, through
 * [DeclaredVariables] — the one rule the read inside a stage follows — so a
 * stage that declares a name keeps its own value for that name and inherits
 * the rest.
 *
 * ## Why the form is judged here
 *
 * The judgement needs the declaration and the form together, and both are known
 * only when the declaration is whole. A form that cannot be honoured is refused
 * here instead of being carried into the plan, with the refusal [FormRules]
 * names.
 */
internal object PipelineAssembly {

    /**
     * The plan the collected facts assemble into.
     *
     * The stages are built in the order their builders arrive, each with the
     * variables of the pipeline merged under its own; the parameters enter in
     * declaration order, as a copy the caller cannot change afterwards; the
     * environment and the `post` enter as they were declared; and the form
     * enters only when [FormRules] judges that it can be honoured.
     *
     * @param stageBuilders the builders the declaration collected, in written order
     * @param parameters the parameters the declaration collected, in written order
     * @param environment the variables the pipeline declares, or null when it declares none
     * @param post the `post` blocks the pipeline declares
     * @param form the presentation the pipeline declares, or null when it declares none
     * @throws IllegalArgumentException when [form] cannot be honoured against [parameters]
     */
    fun assemble(
        stageBuilders: List<StageBuilder>,
        parameters: List<ParameterSpec>,
        environment: EnvironmentSpec?,
        post: PostConditionSpec,
        form: FormDescriptor?,
    ): PipelineSpec =
        PipelineSpec(
            stages = stages(stageBuilders, environment),
            parameters = parameters.toList(),
            environment = environment?.values,
            post = post,
            form = validatedForm(parameters, form),
        )

    /**
     * The stages of the plan, in the order their builders arrive.
     *
     * Each stage carries the variables the pipeline declares under the ones it
     * declares itself, name by name: a stage that declares none runs with the
     * pipeline's, and a stage that declares a name keeps its own value for it.
     *
     * @param environment the variables the pipeline declares, or null when it declares none
     */
    fun stages(
        stageBuilders: List<StageBuilder>,
        environment: EnvironmentSpec?,
    ): List<StageSpec> =
        stageBuilders.map { builder ->
            val stage = builder.build()
            stage.copy(
                environment = DeclaredVariables.merged(environment?.values, stage.environment),
            )
        }

    /**
     * The form [parameters] can honour, or null when the declaration carries none.
     *
     * @throws IllegalArgumentException when [form] cannot be honoured; the message
     *   carries the reason and the detail that names the offending declaration
     */
    fun validatedForm(
        parameters: List<ParameterSpec>,
        form: FormDescriptor?,
    ): FormDescriptor? {
        if (form == null) return null
        FormRules.refusal(parameters, form)?.let { refusal ->
            throw IllegalArgumentException(
                "the form cannot be honoured (" + refusal.reason + "): " + refusal.detail,
            )
        }
        return form
    }
}
