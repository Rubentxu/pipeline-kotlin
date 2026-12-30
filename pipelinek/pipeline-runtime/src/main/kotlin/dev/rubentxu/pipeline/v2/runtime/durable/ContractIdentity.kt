package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationInput
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.step.BodyAggregateIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * The contractual identity of a body aggregate: a pure function of the
 * parent body path and the declared policy.
 *
 * The fingerprint is computed once per aggregate, from already-read facts,
 * and returned to the caller, which hands it to the engine that owns the
 * aggregate. No attempt number enters the computation — the identity is
 * per aggregate, not per attempt — so the same parent path and policy
 * always yield the same fingerprint, and a policy change yields a
 * different one: a durable row written under another policy is divergence,
 * never a continuation.
 *
 * The parameter spellings, the stable per-aggregate run ids and the replay
 * policies are part of the identity: rows persisted by an earlier
 * computation reconcile against these exact values, so they do not move.
 */
internal object ContractIdentity {

    /** The declared policy whose contract the fingerprint identifies. */
    sealed interface Policy {

        /** The `core.retry` contract: the body is dispatched up to [maxAttempts] times. */
        data class Retry(val maxAttempts: Int) : Policy

        /** The wait-until contract: [initialRecurrencePeriodMs] before the first poll, backoff up to [maxBackoffMs]. */
        data class WaitUntil(
            val initialRecurrencePeriodMs: Long,
            val maxBackoffMs: Long,
        ) : Policy
    }

    fun fingerprint(parentBodyPath: List<BlockSegment>, policy: Policy): Fingerprint = when (policy) {
        is Policy.Retry -> fingerprint(
            stepId = BodyAggregateIdentity.RetryControlRow.key.value,
            runId = RETRY_CONTRACT_RUN_ID,
            replayPolicy = ReplayPolicy.MEMOIZED,
            params = mapOf(
                "maxAttempts" to JsonPrimitive(policy.maxAttempts),
                "parentBodyPath" to encodedParentBodyPath(parentBodyPath),
            ),
        )

        is Policy.WaitUntil -> fingerprint(
            stepId = BodyAggregateIdentity.WaitUntilControlRow.key.value,
            runId = WAIT_UNTIL_CONTRACT_RUN_ID,
            replayPolicy = ReplayPolicy.NEVER,
            params = mapOf(
                "initialRecurrencePeriodMs" to JsonPrimitive(policy.initialRecurrencePeriodMs),
                "maxBackoffMs" to JsonPrimitive(policy.maxBackoffMs),
                "parentBodyPath" to encodedParentBodyPath(parentBodyPath),
            ),
        )
    }

    private fun fingerprint(
        stepId: String,
        runId: String,
        replayPolicy: ReplayPolicy,
        params: Map<String, JsonElement>,
    ): Fingerprint {
        val input = OperationInput(
            stepId = stepId,
            params = params,
            runId = runId,
            attempt = AGGREGATE_ATTEMPT,
        )
        return Fingerprint.compute(input, stepId, replayPolicy, AGGREGATE_ATTEMPT)
    }

    private fun encodedParentBodyPath(parentBodyPath: List<BlockSegment>): JsonArray =
        JsonArray(parentBodyPath.map { JsonPrimitive(it.encoded) })

    // Stable per aggregate, deliberately not per attempt: the attempt number
    // of the dispatch that happens to compute the identity must not move it.
    private const val AGGREGATE_ATTEMPT = 1
    private const val RETRY_CONTRACT_RUN_ID = "retry-contract"
    private const val WAIT_UNTIL_CONTRACT_RUN_ID = "wait-until-contract"
}
