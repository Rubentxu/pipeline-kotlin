package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.RunIdGenerator

/**
 * Durable run selection helpers extracted from Main.kt.
 * - [selectDurableRun] routes a [DurableRunPolicy] to either a reused run
 *   or a freshly generated one. Selection GENERATES a fresh identity but does
 *   not publish it: the caller records the run's inputs first and only then
 *   publishes the identity with [RunIdDirectory.record], so a crash between
 *   the two writes leaves an orphan record nobody points at, never a
 *   resumable run without its inputs.
 * - [generateFreshRun] only mints the identity; publishing is the caller's
 *   second step, after [RunInputsCarrier.record].
 * Both helpers are stateless (no closures over Main.kt state), so they live
 * alongside the durable-run types ([DurableRunPolicy], [RunIdDirectory],
 * [StoredRunId], [DurableRunSelection], [RunIdGenerator]) in the same package.
 * A [CorrelationId] is plumbed through
 * [selectDurableRun] and published alongside the [dev.rubentxu.pipeline.v2.domain.RunId]
 * via [RunIdDirectory.record] once the inputs are recorded. The correlation is durable and survives
 * the durable run selection.
*/
internal fun selectDurableRun(
    policy: DurableRunPolicy,
    runIdDirectory: RunIdDirectory,
    definitionId: dev.rubentxu.pipeline.v2.domain.DefinitionId,
    runIdGenerator: RunIdGenerator,
    correlationId: CorrelationId? = null,
): DurableRunSelection = when (policy) {
    DurableRunPolicy.ReusePriorRun -> when (val stored = runIdDirectory.findLastRunId(definitionId)) {
        is StoredRunId.Found -> DurableRunSelection.Reused(
            stored.runId,
            stored.correlationId ?: correlationId,
            stored.legacyFormat,
        )
        StoredRunId.Missing -> generateFreshRun(runIdGenerator, correlationId)
    }
    DurableRunPolicy.ResumePriorRun -> when (val stored = runIdDirectory.findLastRunId(definitionId)) {
        is StoredRunId.Found -> DurableRunSelection.Reused(
            stored.runId,
            stored.correlationId ?: correlationId,
            stored.legacyFormat,
        )
        StoredRunId.Missing -> throw IllegalArgumentException(
            "No prior run recorded for this pipeline definition; " +
                "--resume requires a previous run executed with the same --db/--control-root"
        )
    }
    DurableRunPolicy.StartFreshRun -> generateFreshRun(runIdGenerator, correlationId)
}

/**
 * Mints a fresh run identity WITHOUT publishing it.
 *
 * Publishing is deliberately not done here: the caller records the run's inputs
 * under the minted identity first and publishes the identity only afterwards.
 * A crash between the two writes then leaves a record no run points at, and
 * the previously published run —record included— stays the resumable one.
 */
internal fun generateFreshRun(
    runIdGenerator: RunIdGenerator,
    correlationId: CorrelationId? = null,
): DurableRunSelection.StartedFresh {
    val runId = runIdGenerator.next()
    return DurableRunSelection.StartedFresh(runId, correlationId)
}
