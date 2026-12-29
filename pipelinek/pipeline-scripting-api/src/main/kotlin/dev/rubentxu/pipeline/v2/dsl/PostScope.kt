package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FailureKind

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
     *   reports declare failures or errors, or declare no test at all. In a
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
