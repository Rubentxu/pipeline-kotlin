package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FailureKind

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
            StepArguments.withTools(requirements = requirements, steps = inner.capture()),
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
            StepArguments.withEnvironment(reference = reference, steps = inner.capture()),
        )
    }
}
