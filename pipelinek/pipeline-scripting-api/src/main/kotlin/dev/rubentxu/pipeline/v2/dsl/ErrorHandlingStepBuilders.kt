package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.CatchErrorBuildResult

/**
 * The error-handling family of the stage scope: the builders that fold the
 * outcome of a body instead of failing the stage with it.
 *
 * The members of [StageScope] keep their signatures, their values by default
 * and their deprecations, because the synthetics that carry those values are
 * bound to the class that declares them; the bodies live here, grouped by
 * the step family they construct.
 */
internal object ErrorHandlingStepBuilders {

    /** Declares the typed `catchError` fold over the body [block] opens in [scope]. */
    fun catchError(
        scope: StageScopeCore,
        buildResult: CatchErrorBuildResult,
        stageResult: CatchErrorBuildResult?,
        message: String?,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = scope.blockScope("catchError")
        inner.block()
        scope.sequence.declare(StepSpec.CatchError(
            buildResult = buildResult,
            stageResult = stageResult,
            message = message,
            steps = inner.steps(),
        ))
    }

    /**
     * Declares the fold of the historical string spelling.
     *
     * The tokens are parsed here, at construction, so a token the legacy
     * vocabulary does not know refuses the pipeline before it exists.
     */
    fun catchError(
        scope: StageScopeCore,
        buildResult: String?,
        stageResult: String?,
        message: String?,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = scope.blockScope("catchError")
        inner.block()
        scope.sequence.declare(StepSpec.CatchError(
            buildResult = LegacyResultVocabulary.catchBuildResult(buildResult, "buildResult"),
            stageResult = LegacyResultVocabulary.catchStageResult(stageResult),
            message = message,
            steps = inner.steps(),
        ))
    }

    /** Declares the `warnError` fold over the body [block] opens in [scope]. */
    fun warnError(
        scope: StageScopeCore,
        message: String,
        catchInterruptions: Boolean,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = scope.blockScope("warnError")
        inner.block()
        scope.sequence.declare(StepSpec.WarnError(
            message = message,
            catchInterruptions = catchInterruptions,
            steps = inner.steps(),
        ))
    }

    /** Declares the soft `unstable` marking in [scope]. */
    @Suppress("DEPRECATION") // the only construction site; the member carries the deprecation
    fun unstable(scope: StageScopeCore, message: String) {
        scope.sequence.declare(StepSpec.Unstable(message = message))
    }
}
