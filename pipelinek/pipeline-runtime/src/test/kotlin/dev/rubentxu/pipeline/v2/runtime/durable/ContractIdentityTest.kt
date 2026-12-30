package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationInput
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.step.BodyAggregateIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/**
 * The contractual identity of a body aggregate, as a table of cases.
 *
 * ## The guarantee under trial
 *
 * The fingerprint is a pure function of the parent body path and the
 * declared policy: the same facts always yield the same fingerprint, so
 * recomputing it on a later attempt cannot move it, and any policy or
 * path change yields a different one, so a row persisted under another
 * contract reads as divergence. No attempt number is an input, by
 * construction.
 *
 * ## Why the instrument is this cheap
 *
 * The expected values are written as the direct computations that
 * preceded the extraction — same step id, same parameter spellings, same
 * stable per-aggregate run id, same replay policy — so the table compares
 * the moved computation against the shape that was there before it moved,
 * with no journal, clock or engine involved. A moved spelling turns the
 * equivalence rows red instead of silently re-keying persisted rows.
 */
class ContractIdentityTest {

    private val parentBodyPath = listOf(BlockSegment(2, PluginStepId("core.retry")))

    @Test
    fun `each policy yields the fingerprint its direct computation yielded`() {
        assertEquals(
            expectedRetry(maxAttempts = 3, parentBodyPath = parentBodyPath),
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
        )
        assertEquals(
            expectedRetry(maxAttempts = 3, parentBodyPath = emptyList()),
            ContractIdentity.fingerprint(emptyList(), ContractIdentity.Policy.Retry(maxAttempts = 3)),
        )
        assertEquals(
            expectedWaitUntil(
                initialRecurrencePeriodMs = 250,
                maxBackoffMs = 5_000,
                parentBodyPath = parentBodyPath,
            ),
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
        )
    }

    @Test
    fun `the same parent path and policy always yield the same fingerprint`() {
        assertEquals(
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
        )
        assertEquals(
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
        )
    }

    @Test
    fun `a policy change changes the fingerprint`() {
        assertNotEquals(
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 4)),
        )
        assertNotEquals(
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 251, maxBackoffMs = 5_000),
            ),
        )
        assertNotEquals(
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_001),
            ),
        )
    }

    @Test
    fun `a parent path change changes the fingerprint and policies never collide`() {
        val deeperPath = parentBodyPath + BlockSegment(1, PluginStepId("core.wait-until"))
        assertNotEquals(
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
            ContractIdentity.fingerprint(deeperPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
        )
        assertNotEquals(
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
            ContractIdentity.fingerprint(
                deeperPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
        )
        assertNotEquals(
            ContractIdentity.fingerprint(parentBodyPath, ContractIdentity.Policy.Retry(maxAttempts = 3)),
            ContractIdentity.fingerprint(
                parentBodyPath,
                ContractIdentity.Policy.WaitUntil(initialRecurrencePeriodMs = 250, maxBackoffMs = 5_000),
            ),
        )
    }

    private fun expectedRetry(maxAttempts: Int, parentBodyPath: List<BlockSegment>): Fingerprint {
        val input = OperationInput(
            stepId = BodyAggregateIdentity.RetryControlRow.key.value,
            params = mapOf(
                "maxAttempts" to JsonPrimitive(maxAttempts),
                "parentBodyPath" to JsonArray(parentBodyPath.map { JsonPrimitive(it.encoded) }),
            ),
            runId = "retry-contract",
            attempt = 1,
        )
        return Fingerprint.compute(
            input,
            BodyAggregateIdentity.RetryControlRow.key.value,
            ReplayPolicy.MEMOIZED,
            1,
        )
    }

    private fun expectedWaitUntil(
        initialRecurrencePeriodMs: Long,
        maxBackoffMs: Long,
        parentBodyPath: List<BlockSegment>,
    ): Fingerprint {
        val input = OperationInput(
            stepId = BodyAggregateIdentity.WaitUntilControlRow.key.value,
            params = mapOf(
                "initialRecurrencePeriodMs" to JsonPrimitive(initialRecurrencePeriodMs),
                "maxBackoffMs" to JsonPrimitive(maxBackoffMs),
                "parentBodyPath" to JsonArray(parentBodyPath.map { JsonPrimitive(it.encoded) }),
            ),
            runId = "wait-until-contract",
            attempt = 1,
        )
        return Fingerprint.compute(
            input,
            BodyAggregateIdentity.WaitUntilControlRow.key.value,
            ReplayPolicy.NEVER,
            1,
        )
    }
}
