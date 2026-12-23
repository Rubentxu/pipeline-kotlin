package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.ParameterCondition

/**
 * Top-level `pipeline { }` DSL entry point.
 * Example:
 * ```
 * pipeline {
 *     stages {
 *         stage("Build") {
 *             echo("hello")
 *             sh("echo from sh")
 *         }
 *     }
 * }
 * ```
*/
fun pipeline(block: PipelineScope.() -> Unit): PipelineSpec =
    buildPipeline(currentRuntimeConfig(), PipelineInputs.EMPTY, block)

/**
 * Top-level `pipeline { }` entry point that builds the plan from the values a run was GIVEN.
 *
 * The block and the plan it produces are the same as [pipeline]; what changes is where
 * [PipelineScope.paramValue] and [StageScope.paramValue] find their values. A script evaluated
 * by the product's scripting host does not call this function by name: the host provides the
 * [PipelineInputs] of the run as an implicit receiver, and the script's `pipeline { }` call
 * resolves to [PipelineInputs.pipeline], which is this same entry point.
 *
 * @param inputs the delivered values of the run
 * @param block the declaration of the pipeline, written with [PipelineScope]
 */
fun pipeline(inputs: PipelineInputs, block: PipelineScope.() -> Unit): PipelineSpec =
    buildPipeline(currentRuntimeConfig(), inputs, block)

/**
 * Sets the [dev.rubentxu.pipeline.v2.domain.RuntimeConfig] the DSL `pwd()` /
 * `isUnix()` synchronous helpers read from for the current thread.
 * Production adapters (the `pipeline-application` CLI) call this before
 * compiling and executing a user pipeline script so synchronous return
 * values reflect the host environment instead of placeholder values. Tests
 * can call it with a deterministic `MapRuntimeConfig`. Nested calls are
 * supported via a stack; the previous config is restored on `clear()`.
*/
public object DslRuntimeConfigScope {
    private val stack: ThreadLocal<ArrayDeque<dev.rubentxu.pipeline.v2.domain.RuntimeConfig>> =
        ThreadLocal.withInitial { ArrayDeque() }

    @JvmStatic
    fun set(config: dev.rubentxu.pipeline.v2.domain.RuntimeConfig) {
        stack.get().addLast(config)
    }

    @JvmStatic
    fun clear() {
        val q = stack.get()
        if (q.isNotEmpty()) q.removeLast()
        if (q.isEmpty()) stack.remove()
    }

    @JvmStatic
    fun current(): dev.rubentxu.pipeline.v2.domain.RuntimeConfig =
        stack.get().lastOrNull() ?: StubRuntimeConfig
}

internal fun currentRuntimeConfig(): dev.rubentxu.pipeline.v2.domain.RuntimeConfig =
    DslRuntimeConfigScope.current()

/**
 * Variant of [pipeline] that accepts an explicit `RuntimeConfig` so the DSL
 * stays decoupled from global JVM state.
 * Production callers (the `pipeline-application` CLI) should pass the
 * `SystemRuntimeConfig` adapter. Tests can pass a deterministic
 * `MapRuntimeConfig`.
*/
fun pipeline(
    runtimeConfig: dev.rubentxu.pipeline.v2.domain.RuntimeConfig,
    block: PipelineScope.() -> Unit,
): PipelineSpec = buildPipeline(runtimeConfig, PipelineInputs.EMPTY, block)

/**
 * Variant of [pipeline] that takes both the explicit `RuntimeConfig` and the values a run was
 * given.
 *
 * @param runtimeConfig where `env(name)` and the platform helpers answer from
 * @param inputs the delivered values of the run
 * @param block the declaration of the pipeline, written with [PipelineScope]
 */
fun pipeline(
    runtimeConfig: dev.rubentxu.pipeline.v2.domain.RuntimeConfig,
    inputs: PipelineInputs,
    block: PipelineScope.() -> Unit,
): PipelineSpec = buildPipeline(runtimeConfig, inputs, block)

/**
 * The ONE construction every `pipeline { }` spell ends in.
 *
 * The four entry points differ only in where the runtime config and the delivered values come
 * from; a second copy of the construction would be a second place for the plan to be built
 * differently.
 */
internal fun buildPipeline(
    runtimeConfig: dev.rubentxu.pipeline.v2.domain.RuntimeConfig,
    inputs: PipelineInputs,
    block: PipelineScope.() -> Unit,
): PipelineSpec {
    val scope = PipelineScope(runtimeConfig)
    scope.bindInputs(inputs)
    scope.block()
    return PipelineSpec(
        stages = scope.buildStages(),
        parameters = scope.buildParameters(),
        environment = scope.buildEnvironment(),
        post = scope.buildPost(),
        form = scope.buildForm(),
    )
}

/**
 * The marker of the pipeline layer: the scope a `pipeline { }` block opens.
 *
 * A DSL marker hides an outer receiver that carries the SAME marker, so the
 * scopes of one layer do not see each other: a call that would resolve to the
 * outer scope is refused by the compiler instead of running on it.
 *
 * The four markers of the DSL are separate annotations, not a hierarchy, so
 * the layers do not hide each other: the pipeline scope's calls stay
 * reachable from a `stages { }` block, and a `stages { stages { ... } }`
 * nesting compiles. What a block of one layer may use from another layer is
 * decided by the scopes themselves, not by the compiler.
 *
 * What these markers do NOT do: they do not change the API surface and they
 * add no runtime check. Their effect is compile-time: a scope of the same
 * layer cannot be reached by mistake, so a pipeline that relied on an outer
 * scope's call is refused by the compiler and needs the scope's own spelling.
 */
@DslMarker
annotation class PipelineDslMarker

/**
 * The marker of the stage layer: the scope a `stages { }` block opens.
 *
 * It separates the stage layer from itself: a scope carrying this marker
 * nested inside another scope carrying it does not see the outer one, so the
 * compiler refuses a call that would resolve to the outer scope. Only the
 * stages scope carries it today, so the layer has a single scope and the rule
 * has nothing to hide yet.
 */
@DslMarker
annotation class StageDslMarker

/**
 * The marker of the step layer: the scopes a step body opens — the stage
 * scope, the directives scope, the environment and options scopes, the
 * parallel, branch and script scopes.
 *
 * It separates the step layer from itself: inside a branch the parallel
 * scope's own calls are out of reach, and inside a step body the stage
 * scope's own calls are out of reach. The stage scope and the directives
 * scope share it, so a directives block cannot reach the stage scope's calls
 * either.
 */
@DslMarker
annotation class StepDslMarker

/**
 * The marker of the post layer: the scopes a post-condition block opens.
 *
 * It separates the post layer from itself, so the outer post scope's calls
 * are out of reach from inside the steps of a post condition.
 */
@DslMarker
annotation class PostDslMarker

/**
 * Receiver scope for the `stages { }` block inside `pipeline { }`.
*/
@PipelineDslMarker
class PipelineScope(
    private val runtimeConfig: dev.rubentxu.pipeline.v2.domain.RuntimeConfig =
        currentRuntimeConfig(),
) {
    private val stageBuilders = mutableListOf<StageBuilder>()
    private val parameterSpecs = mutableListOf<dev.rubentxu.pipeline.v2.domain.ParameterSpec>()

    /**
     * The presentation the pipeline declares, or null when it declares none.
     */
    private var formScope: FormScope? = null

    /**
     * The values the run that is building this plan was given.
     *
     * The map holds what the run DELIVERED, never the defaults of the declaration: the
     * defaults are read from [parameterSpecs] by the same rule the admission of the run
     * applies, so the delivered values and the declared ones are not conflated here.
     * The map is EMPTY for a plan built without a run that gave values, and that is the
     * plan the product built before these values existed.
     */
    private var deliveredParameters: Map<String, String> = emptyMap()

    /**
     * The values the run that is building this plan was given.
     *
     * It is the one way the delivered values reach this scope, and the caller is the
     * entry point that was handed the [PipelineInputs] of the run. A scope built without
     * it reads a plan whose parameters resolve to their declared defaults or stay absent.
     */
    internal fun bindInputs(inputs: PipelineInputs) {
        deliveredParameters = inputs.values
    }

    /**
     * The read of the delivered values of this scope: the declaration collected so far and the
     * values the run was given, through the ONE rule that resolves them.
     *
     * It is a function and not a stored reader because the declaration grows while the block
     * runs: a parameter declared after a read is not declared while the read happens.
     */
    private fun parameterReader(): ParameterReader =
        ParameterReader({ parameterSpecs }, deliveredParameters)

    /**
     * The variables the pipeline declares, and the default the stages that
     * declare none run with.
     *
     * The variables are handed to every stage the pipeline opens, and a stage
     * that declares its own keeps it: the pipeline's variables are the DEFAULT
     * of a stage.
     */
    private var pipelineEnvironment: EnvironmentSpec? = null
    private var pipelinePost: PostConditionSpec = PostConditionSpec()

    fun stages(block: StagesScope.() -> Unit) {
        val scope = StagesScope(runtimeConfig)
        // The VARIABLES the pipeline carries are handed to the stages as they
        // are KNOWN at this point. A declaration written AFTER this block is
        // applied to the stages anyway, by [buildStages], but a READ inside a
        // stage cannot see it: the read happens while the plan is built, and the
        // plan is built while this block runs. That is the same order rule the
        // stage level already states — the `environment { }` block has to be
        // written BEFORE the step that reads the variable.
        scope.pipelineEnvironment = pipelineEnvironment
        // The values arrive the same way the variables do: what the pipeline DECLARED
        // before this block is what a read inside a stage sees, because the read happens
        // while the plan is built and the plan is built while this block runs.
        scope.parameterReader = parameterReader()
        scope.block()
        scope.buildStageBuilders().forEach { stageBuilders.add(it) }
    }

    /**
     * The variables the pipeline declares for its stages.
     *
     * The block is the same one a stage writes, with the same
     * [PipelineEnvironmentScope.env]: `environment { env("TARGET", "staging") }`.
     *
     * A stage that declares a variable of its own keeps its own value — the
     * precedence is the one the gate already uses, a declaration beats a value
     * that arrives from outside — and a stage that declares none runs with the
     * pipeline's variables. The precedence is decided NAME BY NAME, so a stage
     * that declares `TARGET` still inherits the pipeline's `REGISTRY`.
     *
     * A second block ADDS to the first: the variables of both reach the stages,
     * and the name both declare is the one of the LATER block. The stage level
     * REPLACES instead, so the two levels differ here, and the difference is
     * a decision: a pipeline that declares a variable twice in two blocks has
     * asked for two things, and the one that answers is the last one said.
     *
     * The declaration is read as the script runs, so the `environment { }` block
     * has to be written BEFORE the `stages { }` block for a READ inside a stage
     * to see it. The variables themselves reach the stages either way: they are
     * the environment the steps of those stages run with.
     *
     * @param block the declaration, written with [PipelineEnvironmentScope.env]
     */
    fun environment(block: PipelineEnvironmentScope.() -> Unit) {
        val scope = PipelineEnvironmentScope()
        scope.block()
        val declared = scope.build()
        val previous = pipelineEnvironment?.values
        pipelineEnvironment = EnvironmentSpec(
            if (previous == null) declared else previous + declared,
        )
    }

    /**
     * The `post` blocks the pipeline declares, which run when the PIPELINE
     * closes.
     *
     * The block is the SAME one a stage writes, on the SAME [PostScope], with
     * the same seven conditions: `always`, `success`, `failure`, `unstable`,
     * `aborted`, `unsuccessful` and `cleanup`. There is no second vocabulary
     * for the pipeline level, so what an author knows about a stage's `post`
     * is exactly what an author knows about the pipeline's.
     *
     * The difference is the OUTCOME the conditions are decided over. A stage's
     * `post` reacts to how ITS OWN stage finished; the pipeline's reacts to
     * how the WHOLE RUN finished, so `success` means that every stage
     * succeeded and `failure` that the run failed.
     *
     * A second `post { }` block REPLACES the first, exactly as a stage's does:
     * the pipeline declares one block, and the second one is the declaration.
     *
     * @param block the declaration, written with the seven conditions of
     *   [PostScope]
     */
    fun post(block: PostScope.() -> Unit) {
        val scope = PostScope()
        scope.block()
        pipelinePost = scope.build()
    }

    /**
     * The parameters the pipeline declares it accepts.
     *
     * The block is the author's declaration, and it is carried as data: nothing here decides
     * what a caller may send, and nothing here reads a value. The rules that decide that
     * live in [RunInputs], so the DSL and the checker cannot disagree about what a
     * declaration means.
     */
    fun parameters(block: ParametersScope.() -> Unit) {
        val scope = ParametersScope()
        scope.block()
        parameterSpecs.addAll(scope.build())
    }

    /**
     * The presentation the pipeline declares for the parameters it accepts.
     *
     * The block is OPTIONAL and it is PRESENTATION only: it says where each parameter sits,
     * what it is called and how it is edited, and it says nothing about which values are
     * accepted. A pipeline that declares no block is described by its parameters alone, and a
     * consumer that reads that description is reading the document it already reads.
     *
     * A field names a parameter the `parameters { }` block declares, and it never declares
     * one. A field that names a parameter nobody declares, a field whose widget the declared
     * type cannot honour, a page or a group whose id another one already carries, and a
     * parameter that two fields claim are all refused, with the offending declaration named:
     * a form that cannot be honoured is not a form.
     *
     * @param block the declaration, written with [FormScope]
     */
    fun form(block: FormScope.() -> Unit) {
        val scope = FormScope()
        scope.block()
        formScope = scope
    }

    /**
     * The value of the environment variable named [name].
     *
     * The layers are read in this order, and the first that has an answer wins:
     *
     *  1. the value the pipeline declares with `environment { }`, when it declares one;
     *  2. the effective value of the parameter [name] the pipeline DECLARED with
     *     `parameters { }` — the delivered value or the default of the declaration — the
     *     same value the export writes into the environment of the steps;
     *  3. the value the PROCESS that builds the plan has.
     *
     * A stage that declares `environment { env("TARGET", "staging") }` does not change what
     * this reads at the pipeline level: the declaration belongs to the stage, and it is the
     * stage that reads it. A declared parameter always wins over a variable of the process
     * with the same name, so `env("TARGET")` and the `sh` step see the same value when no
     * scope of the script overrides it. The `parameters { }` block has to be written BEFORE
     * the read, exactly as `environment { }` does: the declaration is the one collected so
     * far.
     *
     * The read happens WHILE THE PLAN IS BUILT, so the value travels inside the
     * plan and a replay reproduces it. It is not read again when the step runs.
     *
     * A variable that is not defined answers null and not an empty text: "not
     * declared" and "declared as empty" are two different statements, and only
     * the second one is a value. An absent parameter — optional, no default, not delivered —
     * answers null, and is exported nowhere.
     *
     * What it cannot answer is the material of a credential. A credential reaches
     * the step through the environment of the child process, and the environment
     * of this process never holds it.
     *
     * @param name the name of the variable, as the operating system spells it
     */
    fun env(name: String): String? {
        val declared = pipelineEnvironment
        if (declared != null) {
            val value = declared.values[name]
            if (value != null) return value
        }
        parameterReader().environmentValue(name)?.let { return it }
        return runtimeConfig.env(name)
    }

    /**
     * The typed value of the parameter [name], read while the plan is built.
     *
     * ## What it answers
     *
     * The value the run was given for the parameter the pipeline DECLARED with
     * `parameters { }` — or the default the declaration carries when the run delivered
     * nothing — as the case its declared type names: [ParameterValue.Text],
     * [ParameterValue.Flag] or [ParameterValue.Choice]. A parameter that declares no
     * default and was not delivered answers [ParameterValue.Absent], which is a state of
     * its own and not the empty text.
     *
     * ## Why it is read HERE
     *
     * Because the read happens while the plan is built, so the value travels inside the
     * plan and a replay of the same run reproduces it. It is not read again when a step
     * runs, and it does not read the process the pipeline runs in: the values come from
     * the map the run was given.
     *
     * ## The order rule
     *
     * The declaration is the one collected SO FAR: the `parameters { }` block has to be
     * written BEFORE the read, exactly as `environment { }` has to be written before the
     * `env(name)` that reads it. A parameter declared after the read is not declared
     * while the read happens.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @throws IllegalArgumentException when [name] is not declared, when its effective value
     *   does not fit the declared type, or when the declaration names a type this product
     *   does not know. The refusal names the parameter and the type, and never repeats the
     *   delivered value.
     */
    fun paramValue(name: String): ParameterValue = parameterReader().value(name)

    /**
     * The stages of the pipeline, with the declarations of the pipeline applied
     * to every stage that declares none of its own.
     *
     * The application happens HERE, at the end of the pipeline's block, so a
     * declaration written after the `stages { }` block still reaches the
     * stages. The stage's own declaration wins over the pipeline's, name by
     * name.
     *
     * It is the ONE place where the pipeline's declarations reach a stage, and
     * the rule of the variables is the one of [DeclaredVariables] — the same
     * rule the READ inside a stage follows, so the two views cannot disagree
     * about which declaration wins.
     */
    fun buildStages(): List<StageSpec> = stageBuilders.map { builder ->
        val stage = builder.build()
        stage.copy(
            environment = DeclaredVariables.merged(pipelineEnvironment?.values, stage.environment),
        )
    }

    fun buildParameters(): List<dev.rubentxu.pipeline.v2.domain.ParameterSpec> =
        parameterSpecs.toList()

    /**
     * The presentation the pipeline declares, or null when it declares none.
     *
     * The judgment happens HERE, where the declaration and the form are both known: the form
     * is judged against the parameters the pipeline declares, and a form that cannot be
     * honoured is refused instead of being carried.
     *
     * @throws IllegalArgumentException when the declared form cannot be honoured; the message
     *   carries the reason and the detail that names the offending declaration.
     */
    internal fun buildForm(): dev.rubentxu.pipeline.v2.domain.FormDescriptor? {
        val scope = formScope ?: return null
        val descriptor = scope.build()
        FormRules.refusal(buildParameters(), descriptor)?.let { refusal ->
            throw IllegalArgumentException(
                "the form cannot be honoured (" + refusal.reason + "): " + refusal.detail,
            )
        }
        return descriptor
    }

    /**
     * The `post` the pipeline declares, or an empty declaration when it
     * declares none.
     */
    fun buildPost(): PostConditionSpec = pipelinePost

    /**
     * The variables the pipeline declares, or `null` when it declares none.
     *
     * `null` and an empty map are different statements: the first says the
     * pipeline declared no variables, and the second says it declared a
     * variable whose name is empty — which the declaration itself cannot
     * express, so the distinction is kept.
     */
    fun buildEnvironment(): Map<String, String>? = pipelineEnvironment?.values
}

/**
 * The marker of the parameters layer: the scope a `parameters { }` block opens.
 *
 * It separates the parameters from the pipeline around it, so a declaration cannot reach
 * the pipeline's own calls and a pipeline cannot reach a declaration's.
 */
@DslMarker
annotation class ParametersDslMarker

/**
 * Receiver scope for the `parameters { }` block inside `pipeline { }`.
 *
 * The scope offers one function per type the product knows, and no other way to declare a
 * parameter: a type the product cannot check a value against is a type a caller could never
 * satisfy, so it is not expressible here.
 *
 * A declaration says what a caller has to deliver (`required`), the value a caller receives
 * when it delivers nothing (`defaultValue`) and how a form explains the parameter
 * (`description`). The obligation and the value by default are two INDEPENDENT facts: a
 * required parameter may carry a default, and an optional parameter may declare none — in
 * which case an omitted parameter stays ABSENT instead of taking the empty text. When
 * `required` is not written, it keeps the historical rule of the scope: declaring no default
 * required the value.
 */
@ParametersDslMarker
class ParametersScope {
    private val specs = mutableListOf<dev.rubentxu.pipeline.v2.domain.ParameterSpec>()
    private val optionDependencies = mutableMapOf<String, List<String>>()

    /**
     * A parameter that accepts any text.
     *
     * The `defaultValue` is the text a caller receives when it delivers nothing, and it is
     * the name Jenkins gives it; a default of `""` is the empty text and is not the same as
     * declaring none. `required` says whether a caller has to deliver the parameter, and it is
     * not read from the presence of the default. `description` is the text a form shows for
     * the parameter, and `null` declares none. The historical spelling (`default`) is still
     * accepted and still declares the same value; it carries a deprecation notice that names
     * this one.
     */
    fun string(
        name: String,
        defaultValue: String? = null,
        required: Boolean = defaultValue == null,
        description: String? = null,
    ) {
        declare(
            name = name,
            type = RunInputs.TYPE_STRING,
            defaultValue = textOrAbsent(defaultValue),
            required = required,
            description = description,
        )
    }

    /**
     * A text parameter whose value also obeys the constraints [constraints] declares.
     *
     * The block is only another spelling of the constraints the declaration carries: the rules
     * are data, and the validator of the parameter channel judges whether they are legal for
     * the type and whether a value or the default satisfies them. The rest of the declaration
     * is the one [string] documents.
     */
    fun string(
        name: String,
        defaultValue: String? = null,
        required: Boolean = defaultValue == null,
        description: String? = null,
        constraints: ParameterConstraintsScope.() -> Unit,
    ) {
        val scope = ParameterConstraintsScope()
        scope.constraints()
        declare(
            name = name,
            type = RunInputs.TYPE_STRING,
            defaultValue = textOrAbsent(defaultValue),
            required = required,
            description = description,
            constraints = scope.build(),
        )
    }

    /**
     * The ALIAS of [string] that keeps the historical spelling of the value by default.
     *
     * It exists so a script that writes `default = ` still compiles, and it says so: the
     * notice it carries names the spelling that replaces it. When both spellings arrive, the
     * new one wins.
     */
    @Deprecated(
        message = "`default` is the historical spelling of the value by default: use `defaultValue`.",
        replaceWith = ReplaceWith(
            "string(name, defaultValue = defaultValue ?: default, required = required, description = description)",
        ),
    )
    fun string(
        name: String,
        default: String?,
        defaultValue: String? = null,
        required: Boolean = (defaultValue ?: default) == null,
        description: String? = null,
    ) {
        declare(
            name = name,
            type = RunInputs.TYPE_STRING,
            defaultValue = textOrAbsent(defaultValue ?: default),
            required = required,
            description = description,
        )
    }

    /**
     * A parameter that accepts `true` or `false`.
     *
     * The `defaultValue` is written as the boolean it is, and the contract carries that
     * boolean as a boolean and never as a free text: a declaration that carried a text here
     * would let an author write a default the type cannot hold. `required` says whether a
     * caller has to deliver the parameter, and it is not read from the presence of the
     * default. `description` is the text a form shows for the parameter, and `null` declares
     * none. The historical spelling (`default`) is still accepted and still declares the same
     * value; it carries a deprecation notice that names this one.
     */
    fun boolean(
        name: String,
        defaultValue: Boolean? = null,
        required: Boolean = defaultValue == null,
        description: String? = null,
    ) {
        declare(
            name = name,
            type = RunInputs.TYPE_BOOLEAN,
            defaultValue = flagOrAbsent(defaultValue),
            required = required,
            description = description,
        )
    }

    /**
     * The ALIAS of [boolean] that keeps the historical spelling of the value by default.
     *
     * It exists so a script that writes `default = ` still compiles, and it says so: the
     * notice it carries names the spelling that replaces it. When both spellings arrive, the
     * new one wins.
     */
    @Deprecated(
        message = "`default` is the historical spelling of the value by default: use `defaultValue`.",
        replaceWith = ReplaceWith(
            "boolean(name, defaultValue = defaultValue ?: default, required = required, description = description)",
        ),
    )
    fun boolean(
        name: String,
        default: Boolean?,
        defaultValue: Boolean? = null,
        required: Boolean = (defaultValue ?: default) == null,
        description: String? = null,
    ) {
        declare(
            name = name,
            type = RunInputs.TYPE_BOOLEAN,
            defaultValue = flagOrAbsent(defaultValue ?: default),
            required = required,
            description = description,
        )
    }

    /**
     * A parameter that accepts one of the [values].
     *
     * The set is closed: a caller that delivers a text outside it is refused, and the
     * refusal names the parameter. The `defaultValue` has to be one of the texts of the set,
     * and the checker that decides it is the one that checks every value. `required` says
     * whether a caller has to deliver the parameter, and it is not read from the presence of
     * the default. `description` is the text a form shows for the parameter, and `null`
     * declares none. The historical spelling (`default`) is still accepted and still declares
     * the same value; it carries a deprecation notice that names this one.
     */
    fun choice(
        name: String,
        values: List<String>,
        defaultValue: String? = null,
        required: Boolean = defaultValue == null,
        description: String? = null,
    ) {
        declare(
            name = name,
            type = RunInputs.TYPE_CHOICE,
            defaultValue = textOrAbsent(defaultValue),
            required = required,
            description = description,
            choices = values.toList(),
        )
    }

    /**
     * A choice parameter whose value also obeys the constraints [constraints] declares.
     *
     * The closed set stays in [values]; the block may add a pattern, a length or a format the
     * chosen text has to satisfy. A closed set or a range inside the block is refused by the
     * validator, because the choice already is a closed set and is not a numeric text. The rest
     * of the declaration is the one [choice] documents.
     */
    fun choice(
        name: String,
        values: List<String>,
        defaultValue: String? = null,
        required: Boolean = defaultValue == null,
        description: String? = null,
        constraints: ParameterConstraintsScope.() -> Unit,
    ) {
        val scope = ParameterConstraintsScope()
        scope.constraints()
        declare(
            name = name,
            type = RunInputs.TYPE_CHOICE,
            defaultValue = textOrAbsent(defaultValue),
            required = required,
            description = description,
            choices = values.toList(),
            constraints = scope.build(),
        )
    }

    /**
     * The ALIAS of [choice] that keeps the historical spelling of the value by default.
     *
     * It exists so a script that writes `default = ` still compiles, and it says so: the
     * notice it carries names the spelling that replaces it. When both spellings arrive, the
     * new one wins.
     */
    @Deprecated(
        message = "`default` is the historical spelling of the value by default: use `defaultValue`.",
        replaceWith = ReplaceWith(
            "choice(name, values, defaultValue = defaultValue ?: default, required = required, description = description)",
        ),
    )
    fun choice(
        name: String,
        values: List<String>,
        default: String?,
        defaultValue: String? = null,
        required: Boolean = (defaultValue ?: default) == null,
        description: String? = null,
    ) {
        declare(
            name = name,
            type = RunInputs.TYPE_CHOICE,
            defaultValue = textOrAbsent(defaultValue ?: default),
            required = required,
            description = description,
            choices = values.toList(),
        )
    }

    /**
     * A parameter whose texts come from an authorized option provider.
     *
     * The declaration names the provider and the parameters the question depends on, and it
     * carries no text of its own: the texts are resolved when a run is admitted, and the run
     * is refused when the value it carries is not among the ones the provider offers.
     *
     * The dependencies are NAMED here and their types are the types the declaration gives
     * those parameters: the provider is asked with the values the run carries, each read as
     * the type the declaration states.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @param providerId the id of the provider that answers for this parameter
     * @param defaultValue the text a caller receives when it delivers nothing
     * @param required whether a caller has to deliver the parameter
     * @param description the text a form shows for the parameter
     * @param dependsOn the parameters the question depends on
     */
    fun dynamic(
        name: String,
        providerId: String,
        defaultValue: String? = null,
        required: Boolean = defaultValue == null,
        description: String? = null,
        dependsOn: OptionDependenciesScope.() -> Unit = {},
    ) {
        val scope = OptionDependenciesScope()
        scope.dependsOn()
        declare(
            name = name,
            type = RunInputs.TYPE_DYNAMIC,
            defaultValue = textOrAbsent(defaultValue),
            required = required,
            description = description,
            options = dev.rubentxu.pipeline.v2.domain.ParameterOptionSource(providerId),
        )
        val names = scope.build()
        if (names.isNotEmpty()) {
            optionDependencies[name] = names
        }
    }

    /**
     * The declaration every spelling of a parameter ends in.
     *
     * The spellings differ in what the author writes, not in what the run receives: one
     * declaration, one parameter, one value.
     */
    private fun declare(
        name: String,
        type: String,
        defaultValue: dev.rubentxu.pipeline.v2.domain.ParameterDefault,
        required: Boolean,
        description: String?,
        choices: List<String>? = null,
        constraints: dev.rubentxu.pipeline.v2.domain.ParameterConstraints =
            dev.rubentxu.pipeline.v2.domain.ParameterConstraints.NONE,
        options: dev.rubentxu.pipeline.v2.domain.ParameterOptionSource? = null,
    ) {
        specs.add(
            dev.rubentxu.pipeline.v2.domain.ParameterSpec(
                name = name,
                type = type,
                defaultValue = defaultValue,
                choices = choices.orEmpty(),
                required = required,
                description = description,
                constraints = constraints,
                options = options,
            ),
        )
    }

    /**
     * The value by default of a text parameter: the absent declaration when the author wrote
     * no default, and the text it wrote — the empty text included — when it did.
     */
    private fun textOrAbsent(value: String?): dev.rubentxu.pipeline.v2.domain.ParameterDefault =
        if (value == null) {
            dev.rubentxu.pipeline.v2.domain.ParameterDefault.Absent
        } else {
            dev.rubentxu.pipeline.v2.domain.ParameterDefault.Text(value)
        }

    /**
     * The value by default of a boolean parameter: the absent declaration when the author
     * wrote no default, and the boolean it wrote when it did.
     */
    private fun flagOrAbsent(value: Boolean?): dev.rubentxu.pipeline.v2.domain.ParameterDefault =
        if (value == null) {
            dev.rubentxu.pipeline.v2.domain.ParameterDefault.Absent
        } else {
            dev.rubentxu.pipeline.v2.domain.ParameterDefault.Flag(value)
        }

    /**
     * The parameter [name] is part of the run ONLY while the condition holds.
     *
     * A parameter whose condition does not hold is INACTIVE: it is not part of this run, it
     * carries no value, it is not exported to the environment of the steps and its obligation
     * is suspended. A value delivered for an inactive parameter is refused by name.
     *
     * The condition reads other declared parameters, and the declaration is refused when it
     * names one that is not declared, when it compares two sides that cannot be related, or
     * when the conditions of the declaration depend on each other in a cycle.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @param condition the condition that says whether the parameter is part of the run
     * @throws IllegalArgumentException when the declaration does not declare [name]
     */
    fun activeIf(name: String, condition: ParameterConditionScope.() -> ParameterCondition) {
        val index = indexOf(name)
        specs[index] = specs[index].copy(activeIf = condition(ParameterConditionScope()))
    }

    /**
     * The obligation of the parameter [name] holds ONLY while the condition holds.
     *
     * The obligation of a parameter is the conjunction of THREE things: the parameter is part
     * of the run, the declaration says it is required, and this conditional obligation holds.
     * A parameter that is not required is never required, and a required parameter with a
     * conditional obligation is required exactly while the condition holds.
     *
     * The first conjunct is the one that decides what an obligation that does not hold
     * means. While the parameter is part of the run, an obligation that does not hold is not
     * a refusal: the parameter stays part of the run and keeps whatever value it was given.
     * But a parameter that declares an activity condition with [activeIf] and whose activity
     * does not hold is INACTIVE: it is not part of this run at all, its obligation is
     * suspended, it carries no value, it is not among the effective values and it is not
     * exported.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @param condition the condition that says when the obligation holds
     * @throws IllegalArgumentException when the declaration does not declare [name]
     * @see activeIf
     */
    fun requiredIf(name: String, condition: ParameterConditionScope.() -> ParameterCondition) {
        val index = indexOf(name)
        specs[index] = specs[index].copy(requiredIf = condition(ParameterConditionScope()))
    }

    /**
     * The default of the parameter [name] is CHOSEN by a condition.
     *
     * The declaration names the condition and the two defaults it chooses between; the
     * parameter carries the first while the condition holds and the second while it does not.
     * A parameter that carries no default while the condition does not hold is ABSENT, and an
     * absent parameter is not the empty text.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @param block the condition and the two defaults it chooses between
     * @throws IllegalArgumentException when the declaration does not declare [name], or when
     *   it already declares a default
     */
    fun defaultWhen(name: String, block: ParameterConditionalDefaultScope.() -> Unit) {
        val index = indexOf(name)
        val spec = specs[index]
        require(spec.defaultValue == dev.rubentxu.pipeline.v2.domain.ParameterDefault.Absent) {
            "the parameter '$name' already declares a default and cannot declare a conditional one"
        }
        val scope = ParameterConditionalDefaultScope()
        scope.block()
        specs[index] = spec.copy(defaultValue = scope.build(name))
    }

    /**
     * The position of the parameter [name] in the declaration, or the refusal that it is not
     * declared.
     */
    private fun indexOf(name: String): Int {
        val index = specs.indexOfFirst { it.name == name }
        require(index >= 0) {
            "the parameter '$name' is not declared by this pipeline"
        }
        return index
    }

    /**
     * The declaration this scope collected.
     *
     * The dependencies of an option source are resolved HERE and not in the block that
     * declares them: the type of a dependency is the type the declaration gives that
     * parameter, and the declaration is whole only when the block ends.
     *
     * @throws IllegalArgumentException when a dependency names a parameter the declaration
     *   does not declare.
     */
    fun build(): List<dev.rubentxu.pipeline.v2.domain.ParameterSpec> {
        if (optionDependencies.isEmpty()) return specs.toList()
        val declared = specs.associateBy { it.name }
        return specs.map { spec ->
            val names = optionDependencies[spec.name] ?: return@map spec
            val source = spec.options ?: return@map spec
            spec.copy(
                options = source.copy(
                    dependencies = names.map { name ->
                        val type = declared[name]?.type
                            ?: throw IllegalArgumentException(
                                "the options of the parameter '${spec.name}' depend on the " +
                                    "parameter '$name', which the declaration does not " +
                                    "declare",
                            )
                        dev.rubentxu.pipeline.v2.domain.OptionDependency(name, type)
                    },
                ),
            )
        }
    }
}

/**
 * Receiver scope for the dependencies of an option source.
 *
 * The scope collects the parameters the question depends on. The TYPE of each dependency is
 * not written here: it is the type the declaration gives that parameter, and a dependency
 * that named a type of its own would be a second spelling of the same fact.
 */
@ParametersDslMarker
class OptionDependenciesScope {
    private val names = mutableListOf<String>()

    /**
     * The question depends on the parameter [parameter].
     *
     * @param parameter the name of the parameter, as the declaration spells it
     */
    fun dependsOn(parameter: String) {
        names += parameter
    }

    /** The names of the parameters the question depends on, in the order they were written. */
    fun build(): List<String> = names.toList()
}

/**
 * Receiver scope for the `stage("name") { }` block inside `stages { }`.
*/
@StageDslMarker
class StagesScope(
    private val runtimeConfig: dev.rubentxu.pipeline.v2.domain.RuntimeConfig =
        currentRuntimeConfig(),
) {
    private val stageBuilders = mutableListOf<StageBuilder>()

    /**
     * The VARIABLES of the PIPELINE, handed to every stage this scope opens.
     *
     * They are the DEFAULT of a stage: a stage that declares a variable of its
     * own keeps it. What the pipeline declares is applied at the end of the
     * pipeline's block, so the place the declaration is written does not
     * decide which variables a stage runs with.
     */
    internal var pipelineEnvironment: EnvironmentSpec? = null

    /**
     * The read of the delivered values of the run, handed to every stage this scope opens.
     *
     * It is the reader the pipeline built over its own declaration and the values the run
     * was given, so a stage reads the SAME value the pipeline reads and not a second copy.
     */
    internal var parameterReader: ParameterReader = ParameterReader.EMPTY

    /**
     * The typed value of the parameter [name], read while the plan is built.
     *
     * It answers the same value [PipelineScope.paramValue] answers at the pipeline level,
     * and it states the same order rule: the declaration is the one collected before the
     * read.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @throws IllegalArgumentException when [name] is not declared, when its effective value
     *   does not fit the declared type, or when the declaration names a type this product
     *   does not know
     */
    fun paramValue(name: String): ParameterValue = parameterReader.value(name)

    fun stage(name: String, block: StageScope.() -> Unit) {
        val scope = StageScope(name, runtimeConfig)
        scope.pipelineEnvironment = pipelineEnvironment
        scope.parameterReader = parameterReader
        scope.block()
        // Fail closed HERE, while the
        // pipeline is still being built, so an unconsumed MUST_CONSUME carrier
        // can never reach step admission, event emission or a process. This is
        // the earliest point at which the whole block is known and therefore
        // the last point at which a discard is still recoverable without
        // partial effect.
        scope.rejectUnconsumedCarriers()
        stageBuilders.add(scope.toStageBuilder())
    }

    fun buildStageBuilders(): List<StageBuilder> = stageBuilders
}

/**
 * Stub RuntimeConfig used as a default when the DSL is constructed without
 * one. It answers nothing it does not know: no variable, no property, and no
 * platform.
 *
 * The platform it reports is the EMPTY name, and the canonical classification
 * of an empty name is "not a Unix-like platform": a port that has no platform
 * to report cannot answer that the machine is one. So a script built without
 * a port behind it takes the branch that is not the Unix one, and `pwd()`
 * answers the sentinel `<workspace>` as it always does.
 *
 * Production callers must pass an explicit config; see the [pipeline]
 * overload that accepts a [dev.rubentxu.pipeline.v2.domain.RuntimeConfig].
*/
internal object StubRuntimeConfig : dev.rubentxu.pipeline.v2.domain.RuntimeConfig {
    override fun env(name: String): String? = null
    override fun property(name: String): String? = null
    override fun property(name: String, default: String): String = default
    override fun osName(): String = ""
    override fun userDir(): String = ""
}


/**
 * Environment variables scope: the one a STAGE opens.
 *
 * ## Why it carries the marker of the STEP layer
 *
 * The scope is the receiver of an `environment { }` block, and the block DECLARES
 * variables: it says `env("TARGET", "staging")`. The stage's own `env(name)`
 * READS a variable, so the two spellings differ in their ARITY and not in their
 * intent — and a block that declared `env("TARGET")` would read a variable
 * instead of declaring one, silently, with nothing to say so.
 *
 * The stage layer refuses that shape: the scope that opens the block carries
 * [StepDslMarker] and hides the stage's own `env(name)`, so the one-argument
 * call has no receiver to reach and the compiler refuses it.
 *
 * ## Why this scope keeps the reach it was published with
 *
 * The block of a STAGE is published surface, and what is reachable inside it
 * is part of that surface: a script that wrote a call of the pipeline inside a
 * stage's `environment { }` block compiles today. The pipeline level, which is
 * NEW, has a scope of its own — [PipelineEnvironmentScope] — and it is there
 * that the pipeline's calls are kept out of reach. Sharing one scope for the
 * two levels would have taken a published reach away for a change that did
 * not need it.
*/
@StepDslMarker
class EnvironmentScope {
    private val values = mutableMapOf<String, String>()

    fun env(name: String, value: String) {
        values[name] = value
    }

    fun build(): Map<String, String> = values.toMap()
}

/**
 * The scope of the variables a PIPELINE declares.
 *
 * ## Why its OWN scope and not the one of a stage
 *
 * The block that opens at the pipeline level is a NEW surface, and a new
 * surface can have a receiver of its own. [EnvironmentScope] is published
 * since the version 0.36.0 of this module, and what is reachable inside the
 * block of a stage is part of that publication; a scope of its own leaves
 * that reach exactly as it is.
 *
 * ## What the marker of the pipeline layer refuses
 *
 * The block DECLARES variables, and the pipeline's own `env(name)` READS one:
 * the two spellings differ in their arity, and a block that wrote
 * `env("TARGET")` would read a variable instead of declaring one, silently,
 * with nothing to say so. The marker of the pipeline layer keeps that read
 * out of reach here, and it also keeps the pipeline's `stages { }`,
 * `parameters { }`, `buildStages()` and `buildParameters()` out of reach: the
 * block declares variables, and nothing else.
 */
@StepDslMarker
@PipelineDslMarker
class PipelineEnvironmentScope {
    private val values = mutableMapOf<String, String>()

    /**
     * The variable named [name], declared with the value [value].
     */
    fun env(name: String, value: String) {
        values[name] = value
    }

    /**
     * The variables the block declares.
     */
    fun build(): Map<String, String> = values.toMap()
}

/**
 * Options scope for stage configuration.
*/
@StepDslMarker
class OptionsScope {
    /**
     * The declared stage-wide timeout, in seconds.
     * Public, and VALIDATING, which is a correction rather than a detail. This was
     * a bare `var` with no setter, sitting beside `fun timeout(seconds)`, so inside
     * `options { … }` — where this scope is the receiver — `timeout = 5` was a
     * second way in that no diagnostic guarded. That was not hypothetical: two timeout
     * UATs failed to compile when the first fix made the property private, which is the
     * failure recorded two paragraphs down. The fixture that wrote `timeout = 2L` is not in
     * this tree, so the fact is kept and the citation is not.
     * Making the property private was the first fix and it was the WRONG one. It
     * removes the bypass, and it also breaks every existing `.pipeline.kts` that
     * assigns the property, which is a source break in a published DSL surface
     * disguised as a hardening. The full gate caught exactly that: two timeout
     * UATs failed to compile with "Cannot access 'var timeout': it is private".
     * So the property stays and the SETTER validates. That keeps the two syntaxes
     * (`timeout(30)` and `timeout = 30`) while making the unvalidated door
     * impossible rather than merely unused — and the setter and the function
     * delegate to [StageTimeout], so they cannot drift apart, which is what
     * produced the overflow in the first place.
*/
    var timeout: Long? = null
        set(value) {
            require(value == null || StageTimeout.isValid(value)) {
                "options { timeout } must be between 1 and ${StageTimeout.MAX_SECONDS} seconds, " +
                    "was $value. Two separate things are wrong with that: a timeout of zero or " +
                    "less is not a deadline, and a value this large has no millisecond form that " +
                    "fits a Long, so it could never be projected into one. If you meant " +
                    "'no limit', omit the option entirely, which is a different declaration."
            }
            field = value
        }

    fun timeout(seconds: Long) {
        // Author input is validated HERE, at the construction boundary,
        // rather than being carried as a raw Long and rejected later. Two things
        // are decided by doing it now:
        //  - the diagnostic names the author, not an internal carrier;
        //  - `StageOption.Timeout`'s own invariant can then be a plain
        //    precondition, because this is the only way to reach it.
        // Delegates to the validating setter rather than repeating the
        // check, so the function and the property have ONE authority between them.
        timeout = seconds
    }

    fun build(): OptionsSpec = OptionsSpec(timeout)
}

/**
 * Post conditions scope.
*/
@PostDslMarker
class PostScope {
    private val alwaysSteps = StepSequence()
    private val successSteps = StepSequence()
    private val failureSteps = StepSequence()
    private val unstableSteps = StepSequence()
    private val abortedSteps = StepSequence()
    private val unsuccessfulSteps = StepSequence()
    private val cleanupSteps = StepSequence()

    fun always(block: PostStepsScope.() -> Unit) = record(alwaysSteps, block)

    fun success(block: PostStepsScope.() -> Unit) = record(successSteps, block)

    fun failure(block: PostStepsScope.() -> Unit) = record(failureSteps, block)

    fun unstable(block: PostStepsScope.() -> Unit) = record(unstableSteps, block)

    fun aborted(block: PostStepsScope.() -> Unit) = record(abortedSteps, block)

    fun unsuccessful(block: PostStepsScope.() -> Unit) = record(unsuccessfulSteps, block)

    fun cleanup(block: PostStepsScope.() -> Unit) = record(cleanupSteps, block)

    private fun record(into: StepSequence, block: PostStepsScope.() -> Unit) {
        val scope = PostStepsScope()
        scope.block()
        into.declareAll(scope.capture())
    }

    /**
     * The declared blocks, keyed by the closed `PostCondition` set.
     * Multiple blocks under the same condition CONCATENATE in declaration
     * order, which is the author's intent; the execution ORDER across different
     * conditions is not decided here but by the pure
     * [dev.rubentxu.pipeline.v2.domain.post.PostPlanner].
     * Conditions with no declared block are omitted rather than stored empty, so
     * an empty `post { }` produces no entry at all.
*/
    fun build(): PostConditionSpec {
        val conditions = buildMap {
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.ALWAYS, alwaysSteps)
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.SUCCESS, successSteps)
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.FAILURE, failureSteps)
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.UNSTABLE, unstableSteps)
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.ABORTED, abortedSteps)
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.UNSUCCESSFUL, unsuccessfulSteps)
            putIfNotEmpty(dev.rubentxu.pipeline.v2.domain.post.PostCondition.CLEANUP, cleanupSteps)
        }
        return PostConditionSpec(conditions)
    }

    private fun MutableMap<dev.rubentxu.pipeline.v2.domain.post.PostCondition, List<StepSpec>>.putIfNotEmpty(
        condition: dev.rubentxu.pipeline.v2.domain.post.PostCondition,
        steps: StepSequence,
    ) {
        val captured = steps.capture()
        if (captured.isNotEmpty()) put(condition, captured)
    }
}

/**
 * Steps within post condition blocks.
*/
@PostDslMarker
class PostStepsScope : StepEmitter<PostStepsScope> {
    /**
     * The owner of this scope's sequence of steps.
     *
     * The list it writes into is the one this scope publishes: the scope and
     * the owner hold ONE list, and the scope declares into it through the
     * owner.
     */
    private val sequence = StepSequence()

    /**
     * The steps this scope declares.
     *
     * The list belongs to the OWNER and this scope publishes it, so the two are
     * one list and not two.
     */
    val steps: MutableList<StepSpec> get() = sequence.published()

    /** The steps declared so far, as they are: a snapshot. */
    internal fun capture(): List<StepSpec> = sequence.capture()

    fun echo(text: String) {
        sequence.echo(text)
    }

    fun sh(command: String) {
        sequence.shell(command)
    }

    fun error(message: String, failureKind: FailureKind = FailureKind.USER) {
        sequence.error(message, failureKind)
    }

    /**
     * The STABLE historical spelling, kept as a validated adapter.
     * `error` is STABLE. E6b typed the representation
     * (`StepSpec.Error.failureKind`) but this signature is the published authoring surface,
     * so `error("boom", "USER")` keeps compiling and is validated IMMEDIATELY at script
     * construction — see [LegacyResultVocabulary].
     * `failureKind` has NO default here on purpose. With one, `error("boom")` would be
     * ambiguous between the two overloads; without it, the bare call resolves to the typed
     * one and the legacy spelling is only reachable by actually passing a token.
*/
    fun error(message: String, failureKind: String) {
        sequence.error(message, LegacyResultVocabulary.failureKind(failureKind))
    }

    fun sleep(seconds: Long) {
        sequence.sleep(seconds)
    }

    /**
     * Declares the publication of JUnit reports as a finalizer of this post condition.
     *
     * This is the publication-after-failure path: a post block runs whatever the stage
     * outcome was, so declaring the publication under `always` publishes the reports even
     * when the test steps failed. It is hosted here because it is a CORE step the DSL
     * provides itself (`core.junit.publishReports`), not a step a plugin contributes — the
     * plugin refusal below stands untouched, and this emitter delegates to the same payload
     * and the same law as the body-level façade in [JUnitPublicationPayload]: the producer
     * declares the pattern and the format, a glob that matched nothing is never a pass, and
     * expectation and group apply only when declared.
     *
     * @param artifacts the Ant-style pattern declaring which workspace files are the reports.
     * @param reportFormat the format kind the reports claim to carry.
     * @param formatVersion the version of that format.
     * @param mediaType the transport media type, apart from the report semantics.
     * @param required whether a no-match fails the step (default true).
     * @param expectedCount the number of reports the publication must find, when declared.
     * @param expectedGroup the report group label, when declared.
     * @param archiveName the logical name the archive is published with, when declared.
     * @param maxReportBytes the hard cap on the size of a report the parser will read.
     * @param failOnFailure when true, the step fails AFTER publishing when the captured
     *   reports declare failures or errors, or declare no test at all (PKH-973). In a
     *   post condition the publication still precedes the verdict; whether that verdict
     *   replaces an earlier step failure is the engine's post law, not this emitter's.
     */
    fun publishJUnitReports(
        artifacts: String,
        reportFormat: String = JUnitPublicationPayload.JUNIT_XML,
        formatVersion: String = JUnitPublicationPayload.JUNIT_XML_VERSION,
        mediaType: String = JUnitPublicationPayload.JUNIT_XML_MEDIA_TYPE,
        required: Boolean = true,
        expectedCount: Int? = null,
        expectedGroup: String? = null,
        archiveName: String? = null,
        maxReportBytes: Long = JUnitPublicationPayload.DEFAULT_MAX_REPORT_BYTES,
        failOnFailure: Boolean = false,
    ) {
        sequence.declare(
            StepSpec.RegistryStepSpec(
                stepKey = JUnitPublicationPayload.STEP_KEY,
                schemaVersion = "dsl-v1",
                encodedInput = JUnitPublicationPayload.encode(
                    artifacts, reportFormat, formatVersion, mediaType,
                    required, expectedCount, expectedGroup, archiveName, maxReportBytes, failOnFailure,
                ),
            ),
        )
    }
    /**
     * REFUSED: a post condition hosts no step of a plugin.
     *
     * @throws IllegalArgumentException always, and the message names the
     *   restriction and the step it refused.
     */
    override fun registryStep(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
    ) {
        throw IllegalArgumentException(refusesAPluginStep(stepKey))
    }

    /**
     * REFUSED: a post condition hosts no block of a plugin.
     *
     * @throws IllegalArgumentException always, and the message names the
     *   restriction and the step it refused.
     */
    override fun registryBlock(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
        block: PostStepsScope.() -> Unit,
    ) {
        throw IllegalArgumentException(refusesAPluginStep(stepKey))
    }

    /**
     * The refusal, and it says WHAT was refused and WHY.
     */
    private fun refusesAPluginStep(stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId): String =
        "a post condition hosts no step of a plugin: '$stepKey' was refused. The conditions " +
            "that close a stage run the steps the DSL provides (echo, sh, error, sleep) and " +
            "not the steps a plugin contributes."
}

/**
 * Parallel execution scope.
*/
@StepDslMarker
class ParallelScope {
    private val branches = mutableListOf<StepSpec.BranchSpec>()

    fun branch(name: String, block: BranchScope.() -> Unit) {
        val scope = BranchScope()
        scope.block()
        branches.add(StepSpec.BranchSpec(name, scope.capture()))
    }

    fun build(): List<StepSpec.BranchSpec> = branches.toList()
}

/**
 * Branch scope within parallel block.
 *
 * The scope implements the [StepEmitter] contract: a branch is a body of
 * steps of its own, and a plugin's step belongs in a branch as much as it
 * belongs in a stage.
*/
@StepDslMarker
class BranchScope : StepEmitter<BranchScope> {
    /**
     * The owner of this scope's sequence of steps.
     *
     * The list it writes into is the one this scope publishes: the scope and
     * the owner hold ONE list, and the scope declares into it through the
     * owner.
     */
    private val sequence = StepSequence()

    /**
     * The steps this scope declares.
     *
     * The list belongs to the OWNER and this scope publishes it, so the two are
     * one list and not two.
     */
    val steps: MutableList<StepSpec> get() = sequence.published()

    /** The steps declared so far, as they are: a snapshot. */
    internal fun capture(): List<StepSpec> = sequence.capture()

    fun echo(text: String) {
        sequence.echo(text)
    }

    fun sh(command: String) {
        sequence.shell(command)
    }

    fun error(message: String, failureKind: FailureKind = FailureKind.USER) {
        sequence.error(message, failureKind)
    }

    /**
     * The STABLE historical spelling, kept as a validated adapter.
     * `error` is STABLE. E6b typed the representation
     * (`StepSpec.Error.failureKind`) but this signature is the published authoring surface,
     * so `error("boom", "USER")` keeps compiling and is validated IMMEDIATELY at script
     * construction — see [LegacyResultVocabulary].
     * `failureKind` has NO default here on purpose. With one, `error("boom")` would be
     * ambiguous between the two overloads; without it, the bare call resolves to the typed
     * one and the legacy spelling is only reachable by actually passing a token.
*/
    fun error(message: String, failureKind: String) {
        sequence.error(message, LegacyResultVocabulary.failureKind(failureKind))
    }

    fun sleep(seconds: Long) {
        sequence.sleep(seconds)
    }

    /**
     * Changes the current working directory for the duration of the nested
     * Block within this branch (/; the operator's composed
     * property test for parallel { left -> dir("a") -> effect; right ->... }
     * requires [dir] to be available on [BranchScope], not only on
     * [StageScope]). The nested [block] is itself a [BranchScope] body, so the
     * user may write `branch("left") { dir("a") { sh("...") } }`.
*/
    fun dir(path: String, block: BranchScope.() -> Unit) {
        val inner = BranchScope()
        inner.block()
        sequence.dir(path, inner.capture())
    }

    /**
     * Declares a step the plugin's own handler runs.
     *
     * @param stepKey the key the plugin registered its step under.
     * @param encodedInput the step's input, in the plugin's own encoding.
     */
    override fun registryStep(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
    ) {
        sequence.declare(
            StepSpec.RegistryStepSpec(stepKey, "dsl-v1", encodedInput),
        )
    }

    /**
     * Declares a step that carries a body of steps.
     *
     * The body is written in the branch, and the branch is the scope that
     * hosts it: the body of a plugin's block inside a branch is a body of
     * steps of that branch.
     *
     * @param stepKey the key the plugin registered its step under.
     * @param encodedInput the step's input, in the plugin's own encoding.
     * @param block the steps the block governs.
     */
    override fun registryBlock(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
        block: BranchScope.() -> Unit,
    ) {
        val inner = BranchScope()
        inner.block()
        sequence.declare(
            StepSpec.RegistryBlockSpec(stepKey, "dsl-v1", encodedInput, inner.capture()),
        )
    }

    /**
     * `lock` inside a parallel branch. The composed scenario
     * `branch("left") { lock("res") { ... } }` vs a sibling branch contending
     * for the same resource is exactly the case the durable execution lane
     * (`ExecutionLaneId = runId + parallelLineage`) was introduced for: two
     * sibling branches are DIFFERENT lanes and must contend; a nested `lock`
     * on the SAME lane re-enters. Same declarative shape as [dir].
*/
    fun lock(
        resource: String,
        timeoutSeconds: Int? = null,
        reason: String? = null,
        skipIfLocked: Boolean = false,
        block: BranchScope.() -> Unit,
    ) {
        val inner = BranchScope()
        inner.block()
        sequence.lock(
            resource = resource,
            timeoutSeconds = timeoutSeconds,
            reason = reason,
            skipIfLocked = skipIfLocked,
            body = inner.capture(),
        )
    }

    /**
     * `withTools` inside a parallel branch: the steps of the branch run with
     * the tools it declares activated, and no other branch observes them.
     *
     * @param requirements the tools the branch declares, by name and version.
     * @param block the steps that run with them activated.
     */
    fun withTools(
        requirements: List<dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement>,
        block: BranchScope.() -> Unit,
    ) {
        val inner = BranchScope()
        inner.block()
        sequence.declare(
            StepSpec.WithTools(requirements = requirements, steps = inner.capture()),
        )
    }

    fun withTools(
        vararg requirements: dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement,
        block: BranchScope.() -> Unit,
    ) {
        withTools(requirements.toList(), block)
    }

    /**
     * `withEnvironment` inside a parallel branch: the steps of the branch run
     * with the reusable environment it names activated, and no other branch
     * observes it.
     *
     * @param reference the environment, by name and its pinned revision and lock.
     * @param block the steps that run with the environment activated.
     */
    fun withEnvironment(
        reference: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference,
        block: BranchScope.() -> Unit,
    ) {
        val inner = BranchScope()
        inner.block()
        sequence.declare(
            StepSpec.WithEnvironment(reference = reference, steps = inner.capture()),
        )
    }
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
    private val directives: List<dev.rubentxu.pipeline.v2.domain.StageDirective> = emptyList(),
    private val post: PostConditionSpec = PostConditionSpec(),
) {
    fun build(): StageSpec = StageSpec(name, steps, options, environment, directives, post)
}

/**
 * Conversion: turn the DSL flat [StepSpec.CredentialsBinding] into
 * the sealed-typed `:pipeline-domain` [dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec].
 * Scripts produce the flat [StepSpec.CredentialsBinding]; at the executor call
 * site the conversion is performed once, so `:pipeline-credentials-executor`
 * depends on `:pipeline-domain` (typed) instead of the DSL flat shape.
*/
fun StepSpec.CredentialsBinding.toSpec():
    dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec =
    when (kind) {
        StepSpec.CredentialsBinding.Kind.STRING ->
            dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec(
                credentialsId = credentialsId,
                variable = variable
                    ?: throw IllegalArgumentException("STRING binding requires a variable name"),
            )
        StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD ->
            dev.rubentxu.pipeline.v2.domain.credentials.UsernamePasswordBindingSpec(
                credentialsId = credentialsId,
                usernameVariable = usernameVariable
                    ?: throw IllegalArgumentException("USERNAME_PASSWORD binding requires usernameVariable"),
                passwordVariable = passwordVariable
                    ?: throw IllegalArgumentException("USERNAME_PASSWORD binding requires passwordVariable"),
            )
        StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY ->
            dev.rubentxu.pipeline.v2.domain.credentials.SshUserPrivateKeyBindingSpec(
                credentialsId = credentialsId,
                keyFileVariable = keyFileVariable
                    ?: throw IllegalArgumentException("SSH_USER_PRIVATE_KEY binding requires keyFileVariable"),
                passphraseVariable = passphraseVariable,
                usernameVariable = usernameVariable,
            )
        StepSpec.CredentialsBinding.Kind.FILE ->
            dev.rubentxu.pipeline.v2.domain.credentials.FileBindingSpec(
                credentialsId = credentialsId,
                variable = variable
                    ?: throw IllegalArgumentException("FILE binding requires a variable name"),
            )
        StepSpec.CredentialsBinding.Kind.CERTIFICATE ->
            dev.rubentxu.pipeline.v2.domain.credentials.CertificateBindingSpec(
                keystoreVariable = keystoreVariable
                    ?: throw IllegalArgumentException("CERTIFICATE binding requires keystoreVariable"),
                credentialsId = credentialsId,
                aliasVariable = aliasVariable,
                passwordVariable = passwordVariable,
            )
        StepSpec.CredentialsBinding.Kind.ZIP ->
            dev.rubentxu.pipeline.v2.domain.credentials.ZipBindingSpec(
                variable = variable
                    ?: throw IllegalArgumentException("ZIP binding requires a variable name"),
                credentialsId = credentialsId,
            )
        StepSpec.CredentialsBinding.Kind.USERNAME_COLON_PASSWORD ->
            dev.rubentxu.pipeline.v2.domain.credentials.UsernameColonPasswordBindingSpec(
                variable = variable
                    ?: throw IllegalArgumentException("USERNAME_COLON_PASSWORD binding requires a variable name"),
                credentialsId = credentialsId,
            )
    }
