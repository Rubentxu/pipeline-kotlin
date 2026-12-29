package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.RuntimeConfig
import dev.rubentxu.pipeline.v2.domain.scm.CheckoutSpec
import dev.rubentxu.pipeline.v2.domain.scm.GitRemotePolicy
import dev.rubentxu.pipeline.v2.domain.scm.GitScm
import dev.rubentxu.pipeline.v2.domain.scm.Scm

/**
 * Shared mutable state for the stage DSL builders.
 * `[MustUseReturnValues]` is applied at
 * CLASS level, not per function, because Kotlin 2.4 restricts the annotation to
 * targets `file` and `class`.
 * Class level is also the semantically right granularity here: it covers every
 * pure builder declared on this scope, so a future `PURE_BUILDER` added to this
 * class inherits the gate without anyone having to remember to annotate it. The
 * class is annotated rather than the file because the file also declares the
 * top-step scope, whose functions are a different concern.
 * The annotation constrains the FATE OF A RETURNED CARRIER, not effects: the
 * `PURE_BUILDER`s here still emit no step and no event. Functions returning
 * `Unit` are unaffected, as are fail-closed stubs returning `Nothing` (a
 * `Nothing` result is never discarded — it never returns).
 * SCOPE HONESTY: this annotation is inherited by the whole scope hierarchy
 * (`StageScope` -> `StageScopeTopSteps` -> this), which also covers
 * `SCRIPTED_RUNTIME_CALL` builders such as `pwd(..)` and `isUnix()` declared in
 * `StageScope`. Those are NOT MUST_CONSUME: each call already emits a step, so
 * discarding the returned value loses nothing. The manifest records them as
 * MAY_DISCARD, and the compile-time checker cannot be scoped per-builder — it is
 * all-or-nothing per compilation, so it stays silent for them.
 * The annotation is the compile-time first line. The definition of a
 * `.pipeline.kts` turns Kotlin's return-value checker on and raises its
 * diagnostics to errors, so a discarded carrier is refused by the compiler with
 * the line and the column of the call. The second line is the admission-time
 * carrier registry below: it classifies each carrier individually, so it CANNOT
 * be over-applied, and it does not depend on how the script was compiled.
*/
@MustUseReturnValues
open class StageScopeCore(
    protected val stageName: String,
    protected val runtimeConfig: RuntimeConfig,
) {
    /**
     * The owner of this scope's sequence of steps.
     *
     * It is INTERNAL on purpose: the published surface of the scope does not
     * move, and where a step is built is not a consumer's business. The
     * scope writes into the owner and never into a list of its own.
     */
    internal val sequence = StepSequence()

    /**
     * The steps this scope declares.
     *
     * The list belongs to the OWNER and this scope publishes it: the two are
     * ONE list, and the scope declares into it through the owner. A scope that
     * kept a list of its own beside the published one had two lists, and a
     * step could land in the one nobody reads.
     */
    protected val steps: MutableList<StepSpec> get() = sequence.published()

    // ------------------------------------------------------------------
    // Admission-time enforcement
    // ------------------------------------------------------------------
    // WHY THIS EXISTS NEXT TO `@MustUseReturnValues`
    // ================================================
    // The annotation is the FIRST line of defence and it is not sufficient on
    // its own, because its reach depends on HOW the script is compiled: only a
    // compilation with the return-value checker on, and its diagnostics raised
    // to errors, refuses the discard. The definition of a `.pipeline.kts` does
    // both; a compilation that does not use that definition, or that keeps the
    // checker's default WARNING, lets a discarded `@MustUseReturnValues` result
    // compile. This registry does not depend on the compiler at all, so it
    // holds on every path.
    // The rule is expressed as DATA, not as a per-builder name check:
    // a PURE_BUILDER registers the carrier it hands out, and a consumer
    // marks that exact carrier as consumed. Anything registered and never
    // marked is rejected. Adding a new MUST_CONSUME builder requires no
    // change here, and no builder is named in this file.
    // THE REGISTRY BELONGS TO THE STAGE, NOT TO THE SCOPE.
    // ======================================================
    // The only admission point is the STAGE (`StagesScope.stage(..)` calls
    // `rejectUnconsumedCarriers()` on the root scope), so the registry is the
    // stage's. A nested scope is a lexical block of the same stage, not a
    // stage of its own: it shares the carrier registry BY REFERENCE, so the
    // stage-level verdict sees every carrier the stage produced and every
    // consumption the stage performed. A carrier produced inside a nested
    // block (`retry`, `dir`, `withCredentials`, `slot`, `catchError`, ...) is
    // therefore refused when the stage never consumes it, and a consumption
    // performed inside a nested block counts for the stage.
    // `internal` keeps this off the published ABI: the registry is an
    // implementation detail of the admission gate.
    internal var carrierRegistry: CarrierRegistry = CarrierRegistry()

    /**
     * Records that [carrier] was produced by a pure builder and must be
     * consumed by the end of the stage.
*/
    protected fun <T : Any> registerMustConsume(carrier: T, builderName: String): T {
        carrierRegistry.register(carrier, builderName)
        return carrier
    }

    /**
     * Marks [carrier] as consumed. A carrier is marked by IDENTITY, not by
     * "some builder was called": `checkout(scmGit(..).scm)` reads a
     * PROPERTY of the carrier, so the carrier object itself is what has to
     * be marked, not the `scm` value inside it.
*/
    protected fun markCarrierConsumed(carrier: Any) {
        carrierRegistry.markConsumed(carrier)
    }

    /**
     * Fails closed when a MUST_CONSUME carrier was produced and discarded.
     * Called at stage construction, which is before any step, event or
     * process is admitted — so the gate cannot produce a partial effect.
*/
    internal fun rejectUnconsumedCarriers() {
        if (carrierRegistry.isEmpty()) return
        val detail = carrierRegistry.discardedDetail()
        // `kotlin.error` EXPLICITO, NOT the bare `error(..)`:
        // this class declares a MEMBER `error(message, failureKind)` that
        // APPENDS a `StepSpec.Error` to the stage, and a member shadows the
        // top-level `kotlin.error` inside the class body. The bare call would
        // therefore append a step instead of refusing the pipeline, and a
        // gate that reports its verdict as a step is not a gate.
        kotlin.error("Pure builder consumption gate: $detail")
    }

    /**
     * The block that opened this scope, or `null` when this scope IS the stage.
     *
     * ## Why the scope knows the NAME of its block
     *
     * A nested scope is a lexical block of the stage that opened it, and only
     * its STEPS reach the plan. A declaration that belongs to the STAGE —the
     * gate, the declarative environment, the options, the post conditions, the
     * directives— would be DROPPED in silence, and a gate that is dropped is a
     * gate that does not gate: the stage runs unconditionally. The scope
     * therefore carries the name of the block that opened it, so the refusal
     * can say WHERE the declaration was written.
     */
    internal var openingBlock: String? = null

    /**
     * The read of the delivered values of the run, as the stage was handed it.
     *
     * The stage does not resolve a value by itself: the reader is the one the pipeline
     * built over its own declaration and the map the run was given, so the stage and the
     * pipeline cannot answer differently about one parameter. A stage built without a
     * pipeline behind it carries the empty reader, and a read through it names the
     * parameter it could not find.
     */
    internal var parameterReader: ParameterReader = ParameterReader.EMPTY

    /**
     * The typed value of the parameter [name], read while the plan is built.
     *
     * It answers the same value [PipelineScope.paramValue] answers, and it is the spelling
     * a stage body uses to decide which steps it declares or which text it hands a step.
     * The value is read while the plan is built, so it travels inside the plan and it is
     * not read again when the step runs.
     *
     * @param name the name of the parameter, as the declaration spells it
     * @throws IllegalArgumentException when [name] is not declared, when its effective value
     *   does not fit the declared type, or when the declaration names a type this product
     *   does not know
     */
    fun paramValue(name: String): ParameterValue = parameterReader.value(name)

    /**
     * The scope a block of steps opens, with the NAME of the block.
     *
     * The scope carries the name, and with it the fact that the block has no
     * authority over the stage: the declarations that belong to the stage are
     * refused inside it, where they are written.
     *
     * It is a function of its own and not a parameter of [nestedScope]
     * because that one is PUBLISHED: it is `protected`, it is in the ABI dump,
     * and a change of its signature is a break for whoever extends the scope
     * outside this module. The name of the block is a fact of THIS module, so
     * it travels in a function the ABI does not carry.
     *
     * @param blockName the name of the block that opens the scope, as the
     *   author wrote it.
     */
    internal fun blockScope(blockName: String): StepBodyHostScope =
        StepBodyHostScope(stageName, runtimeConfig).also {
            it.carrierRegistry = carrierRegistry
            it.inheritedEnvironment = visibleEnvironment()
            it.openingBlock = blockName
            it.parameterReader = parameterReader
        }

    protected fun nestedScope(): StageScope =
        StageScope(stageName, runtimeConfig).also {
            it.carrierRegistry = carrierRegistry
            it.inheritedEnvironment = visibleEnvironment()
            it.parameterReader = parameterReader
        }

    fun echo(text: String) {
        sequence.echo(text)
    }

    /**
     * DECLARES the shell step that runs a command.
     *
     * Jenkins hands the captured standard output back to the script that wrote
     * the call. This call returns nothing: it declares the shell, and the
     * captured output stays inside the typed output of the step, and the
     * SCRIPTED form is the one that decodes it back to a String.
     *
     * @param command the command the shell runs
     */
    fun sh(command: String) {
        sequence.shell(command)
    }

    /**
     * DECLARES the shell step that runs a script.
     *
     * Jenkins hands the captured standard output back to the script that wrote
     * the call. This call returns nothing, and that is true with
     * `returnStdout = true` too: the flag asks the step for the captured
     * output, and the captured output stays inside the typed output of the
     * step, and the SCRIPTED form is the one that decodes it back to a String.
     * A shell that exits non-zero under that mode is a failure and not an
     * empty output.
     *
     * @param script the script the shell runs
     * @param isScriptBlock whether the script is a block of shell lines and not
     *   a single command
     * @param returnStdout whether the step asks for the captured standard output
     */
    fun sh(script: String, isScriptBlock: Boolean = false, returnStdout: Boolean = false) {
        sequence.shell(script, isScriptBlock, returnStdout)
    }

    fun error(message: String, failureKind: FailureKind = FailureKind.USER) {
        sequence.error(message, failureKind)
    }

    /**
     * The published spelling of `error` that takes the failure kind as a
     * string token, kept as a validated adapter: `error("boom", "USER")` keeps
     * compiling. The token is validated here, at script-construction time, and
     * an unrecognised one refuses the pipeline before a run exists. See
     * [LegacyResultVocabulary].
     * `failureKind` has no default so that `error("boom")` is not ambiguous between the two
     * overloads; the bare call resolves to the typed one.
*/
    fun error(message: String, failureKind: String) {
        sequence.error(message, LegacyResultVocabulary.failureKind(failureKind))
    }

    fun sleep(seconds: Long) {
        sequence.sleep(seconds)
    }

    fun checkout(scm: Scm) {
        sequence.declare(StepSpec.Checkout(scm))
    }

    /**
     * Takes the whole [CheckoutSpec] so the carrier
     * itself can be marked consumed, not just the `scm` inside it.
     * The existing `checkout(scm: Scm)` stays because it is part of the public
     * surface and a caller may legitimately own a bare [Scm] with no carrier to
     * track. Keeping both is why the gate needs no migration of existing
     * scripts.
*/
    fun checkout(spec: CheckoutSpec) {
        markCarrierConsumed(spec)
        checkout(spec.scm)
    }
    /**
     * PURE_CONSTRUCTOR (the purity rule: no I/O, no clock, no emitted step): builds the
     * [CheckoutSpec] and emits nothing.
     * `git(..)` is defined as `checkout(scmGit(..).scm)`, so this builder MUST NOT emit
     * the step itself: emitting here as well would make one checkout produce TWO
     * `Checkout` steps.
     * Purity constrains EFFECTS, not the
     * fate of the carrier. `[MustUseReturnValues]` makes discarding the
     * `[CheckoutSpec]` a compile error inside `.pipeline.kts` (the definition of a
     * `.pipeline.kts` enables `-Xreturn-value-checker=check` and raises its
     * diagnostics to errors), because a statement-position
     * `scmGit(..)` that compiles would give the author a checkout they silently
     * did not get. The annotation does not change purity: this still returns a value and
     * still emits no step and no event.
*/
    fun scmGit(
        url: String,
        branch: String = "master",
        credentialsId: CredentialsId? = null,
        changelog: Boolean = true,
        poll: Boolean = true,
        relativeTargetDir: String = ".",
    ): CheckoutSpec {
        require(url.isNotBlank()) { "Missing required parameter: url" }
        // The remote is checked HERE, where the author is, and again where the argv is
        // built. git reads an argument that starts with `-` as an OPTION, so a remote
        // shaped like `--upload-pack=…` is an instruction to run a program, not a
        // repository to fetch. Refusing it while the pipeline is being written means the
        // refusal names the mistake before anything runs, and nothing is left half done.
        GitRemotePolicy.requireSafeRemote(url, branch)
        // The carrier is registered as MUST_CONSUME. `checkout(..)` marks
        // it consumed. Nothing else in this file names a builder, so a future
        // PURE_BUILDER inherits the gate by calling this one method.
        return registerMustConsume(
            CheckoutSpec(GitScm(url, branch, credentialsId, changelog, poll, relativeTargetDir)),
            "scmGit",
        )
    }

    fun git(
        url: String,
        branch: String = "master",
        credentialsId: CredentialsId? = null,
        changelog: Boolean = true,
        poll: Boolean = true,
    ) {
        // `git(..)` is the consuming shape: it builds the carrier AND routes it
        // to `checkout`, so the carrier is marked consumed here. Reading
        // `..scm` is the consumption, not a separate statement.
        checkout(scmGit(url, branch, credentialsId, changelog, poll, "."))
    }

    /**
     * The variables the stage declares, and the ones the steps of the stage run with.
     *
     * A scope that opens INSIDE the stage inherits them, and the declaration a
     * nested block may carry never reaches the steps — so it is not read either:
     * a read and the steps have to see the same environment.
     */
    internal var inheritedEnvironment: EnvironmentSpec? = null

    /**
     * The variables the PIPELINE declares, which are the DEFAULT of every stage
     * that declares none of its own.
     *
     * The precedence is the one the gate already uses — a declaration beats a
     * value that arrives from outside — and it is decided NAME BY NAME: a stage
     * that declares `TARGET` keeps its own value and still inherits the
     * pipeline's `REGISTRY`.
     *
     * This is the READ view: it carries what the pipeline had declared when
     * this stage was opened. What the pipeline declares is applied at the end
     * of the pipeline's block, so a declaration written after the `stages { }`
     * block reaches the stages as well.
     */
    internal var pipelineEnvironment: EnvironmentSpec? = null

    /**
     * The environment the steps of this scope run with.
     *
     * The scope that opens a stage declares it. A scope that opens inside that
     * stage inherits it, and the inherited declaration wins over the one the
     * nested scope carries, because a nested declaration never reaches the steps.
     *
     * A stage that declares nothing of its own runs with the variables the
     * PIPELINE declares, and a stage that declares some of them runs with its
     * own value for those and with the pipeline's value for the others.
     */
    private fun visibleEnvironment(): EnvironmentSpec {
        val inherited = inheritedEnvironment
        if (inherited != null) return inherited
        return EnvironmentSpec(declaredEnvironmentValues().orEmpty())
    }

    /**
     * The variables this scope READS: the ones the pipeline declares, with the
     * ones this scope declares winning over them.
     *
     * This is the READ view, and it is not the same thing as the environment
     * the steps run with: a read happens while the plan is built, and the
     * pipeline's declaration is read as the script runs, so a declaration
     * written AFTER the `stages { }` block reaches the steps and not this
     * read. That difference is the ORDER RULE, and it is a decision.
     *
     * The rule of both views is the same one — the declaration of the stage
     * wins, name by name — and it lives in [DeclaredVariables], so the two
     * views cannot disagree about WHICH declaration wins.
     *
     * `null` means "this scope declares no variable", and it is a different
     * statement from "this scope declares none of them": the first leaves the
     * environment of the steps to the layers beneath it.
     */
    internal fun declaredEnvironmentValues(): Map<String, String>? =
        DeclaredVariables.merged(pipelineEnvironment?.values, stageEnvironment?.values)

    /**
     * The value of the environment variable named [name].
     *
     * The layers are read in this order, and the first that has an answer wins:
     *
     *  1. the value the STAGE declares, or the PIPELINE declares when the stage declares none
     *     —`environment { env("TARGET", "staging") }`—;
     *  2. the effective value of the parameter [name] the pipeline DECLARED with
     *     `parameters { }` — the delivered value or the default of the declaration — the same
     *     value the export writes into the environment of the steps;
     *  3. the environment of the PROCESS that builds the plan, through the runtime
     *     configuration port.
     *
     * A declared parameter wins over a variable of the process with the same name, so the body
     * and a `sh` step see the same value unless a scope of the script overrides it; a scope
     * that overrides it changes this view and the environment of the steps without rewriting
     * [paramValue], which still answers the typed parameter.
     *
     * The read happens WHILE THE PLAN IS BUILT, so the value travels inside the
     * plan and a replay reproduces it. It is not read again when the step runs,
     * and a variable that only the machine has at runtime is not visible here.
     *
     * A variable that is not defined answers null and not an empty text: "not
     * declared" and "declared as empty" are two different statements, and only
     * the second one is a value. An absent parameter answers null.
     *
     * What it cannot answer is the material of a credential. A credential reaches
     * the step through the environment of the child process, and the environment
     * of this process never holds it.
     *
     * The declaration is read as the script runs, so the `environment { }` block and the
     * `parameters { }` block have to be written BEFORE the step that reads the variable.
     *
     * @param name the name of the variable, as the operating system spells it
     */
    fun env(name: String): String? =
        visibleEnvironment().values[name]
            ?: parameterReader.environmentValue(name)
            ?: runtimeConfig.env(name)

    /**
     * The variables the STAGE declares.
     *
     * The declaration belongs to the stage, so it is refused inside a block
     * that carries steps: a nested block has no authority over the stage, and
     * a declaration that never reaches the plan is a declaration that lies.
     *
     * @param block the declaration, written with [EnvironmentScope.env]
     * @throws IllegalArgumentException when this scope was opened by a block
     *   that carries steps
     */
    fun environment(block: EnvironmentScope.() -> Unit) {
        StageAuthority.require(openingBlock, "environment")
        val scope = EnvironmentScope()
        scope.block()
        stageEnvironment = EnvironmentSpec(scope.build())
    }

    protected var stageEnvironment: EnvironmentSpec? = null

    /**
     * The options the STAGE declares.
     *
     * The declaration belongs to the stage, so it is refused inside a block
     * that carries steps.
     *
     * @param block the declaration, written with [OptionsScope]
     * @throws IllegalArgumentException when this scope was opened by a block
     *   that carries steps
     */
    fun options(block: OptionsScope.() -> Unit) {
        StageAuthority.require(openingBlock, "options")
        val scope = OptionsScope()
        scope.block()
        stageOptions = scope.build()
    }

    protected var stageOptions: OptionsSpec? = null

    /**
     * The conditions the STAGE closes with.
     *
     * The declaration belongs to the stage, so it is refused inside a block
     * that carries steps.
     *
     * @param block the declaration, written with [PostScope]
     * @throws IllegalArgumentException when this scope was opened by a block
     *   that carries steps
     */
    fun post(block: PostScope.() -> Unit) {
        StageAuthority.require(openingBlock, "post")
        val scope = PostScope()
        scope.block()
        stagePost = scope.build()
    }

    protected var stagePost: PostConditionSpec? = null

    fun parallel(block: ParallelScope.() -> Unit) {
        val scope = ParallelScope()
        scope.block()
        sequence.declare(StepSpec.Parallel(scope.build().map { StepSpec.BranchSpec(it.name, it.steps) }))
    }

    fun withCredentials(binding: StepSpec.CredentialsBinding, block: StepBodyScope.() -> Unit) {
        withCredentials(listOf(binding), block)
    }

    fun withCredentials(
        vararg bindings: StepSpec.CredentialsBinding,
        block: StepBodyScope.() -> Unit,
    ) {
        withCredentials(bindings.toList(), block)
    }

    fun withCredentials(bindings: List<StepSpec.CredentialsBinding>, block: StepBodyScope.() -> Unit) {
        val innerScope = blockScope("withCredentials")
        innerScope.block()
        val primaryId = bindings.firstOrNull()?.credentialsId ?: CredentialsId("")
        val purpose = bindings.firstOrNull()?.variable
            ?: bindings.firstOrNull()?.usernameVariable
            ?: ""
        sequence.declare(
            StepSpec.WithCredentialsBlock(
                credentialsId = primaryId,
                purpose = purpose,
                bindings = bindings,
                steps = innerScope.steps(),
            ),
        )
    }

    fun environment(credentialsId: String, variable: String, block: StepBodyScope.() -> Unit) {
        withCredentials(listOf(StepSpec.CredentialsBinding.string(credentialsId, variable)), block)
    }


    /**
     * The steps of a `script { }` block.
     *
     * The block holds STEPS, the way a stage holds them: every call inside it is a
     * step of its own, with its own identity and its own descriptor. `script {
     * echo("x") }` is a `core.echo` and `script { sh("y") }` is a `core.sh`, and
     * neither of them is folded into a single shell.
     *
     * The steps the block declares are the steps of the stage that opened it: the
     * block opens no scope of its own while the run runs. What it adds is the
     * Kotlin control flow of the author, and that control flow is evaluated while
     * the PLAN is built: an `if` inside the block decides which arm is declared,
     * and only the arm that was taken reaches the plan. A condition that has to
     * be decided while the run runs is written with the `when*` gates.
     *
     * The receiver is the receiver of a stage, so the block carries the whole
     * vocabulary: `echo`, `sh`, `dir`, `retry` and the rest. It does NOT carry a
     * recorder of shell lines: a block of shell lines is ONE step, written with
     * `sh("""…""")`.
     *
     * The `@StepDslMarker` of the scope hides the scope that opened the block
     * inside it, so a call inside the block resolves against the block's own
     * scope and never against the stage that opened it.
     *
     * The block carries STEPS and no authority over the stage: a declaration
     * that belongs to the stage —the gate, the declarative environment, the
     * options, the post conditions and the directives— is refused where it is
     * written, naming the declaration, the block and the place where it
     * belongs. A gate that the block dropped in silence would be a gate that
     * does not gate.
     */
    fun script(block: StepBodyScope.() -> Unit) {
        val inner = blockScope("script")
        inner.block()
        sequence.declareAll(inner.steps())
    }

    /**
     * The block of the STEPS of a stage, as a Jenkinsfile writes it.
     *
     * A Jenkinsfile declares the steps of a stage inside a `steps { }` block:
     *
     * ```groovy
     * stage('build') {
     *     steps {
     *         sh 'make'
     *     }
     * }
     * ```
     *
     * That block is THIS one, and it is here with the name and the shape of
     * Jenkins: a reader who comes from Jenkins writes it, and it compiles.
     *
     * The block holds STEPS, the way a stage holds them: every call inside it is a
     * step of its own, with its own identity and its own descriptor, and those steps
     * are the steps of the stage that opened the block, in the order they were
     * declared. The block is an ENVELOPE: it declares no step of its own, and it
     * opens no scope of its own while the run runs.
     *
     * The body of the stage declares steps too, and the two are ONE list: the
     * steps of the body and the steps of the block, in the order the author wrote
     * them. Neither form is the one the product requires, and neither is the one it
     * refuses.
     *
     * The receiver is the receiver of a stage, so the block carries the whole
     * vocabulary: `echo`, `sh`, `dir`, `retry` and the rest. It does NOT carry a
     * recorder of shell lines: a block of shell lines is ONE step, written with
     * `sh("""…""")`.
     *
     * The `@StepDslMarker` of the scope hides the scope that opened the block
     * inside it, so a call inside the block resolves against the block's own
     * scope and never against the stage that opened it.
     *
     * The block carries STEPS and no authority over the stage: a declaration
     * that belongs to the stage —the gate, the declarative environment, the
     * options, the post conditions and the directives— is refused where it is
     * written, naming the declaration, the block and the place where it
     * belongs. A gate that the block dropped in silence would be a gate that
     * does not gate.
     */
    fun steps(block: StepBodyScope.() -> Unit) {
        val inner = blockScope("steps")
        inner.block()
        sequence.declareAll(inner.steps())
    }

    /**
     * The steps the scope declares, as they are.
     *
     * It is the accessor the scope itself uses to hand its steps to the stage that
     * opened it, and it shares its name with the block of [steps] because the two
     * are about the same thing: the steps of a scope. The arity tells them apart.
     */
    fun steps(): List<StepSpec> = sequence.capture()

}
