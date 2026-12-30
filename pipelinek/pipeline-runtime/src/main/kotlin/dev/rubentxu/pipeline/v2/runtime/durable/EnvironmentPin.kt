package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.DurableOperation
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationInput
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The pinned identity of one environment activation: the operation side of
 * `OperationId+Revision`, answered as pinned or conflict.
 *
 * The first entry of an activation journals the pinned identity it resolved
 * — a name, a revision and a lock — before anything is acquired, so a crash
 * after the row resumes under the same identity and a crash before it ran no
 * effect under any identity yet. A later entry reads that row back and
 * resolves the identity instead of the declared reference: the catalogue may
 * have moved, and the run must not move with it. An identity that cannot be
 * read, or a concurrent entry that pinned a different one, is a typed
 * refusal the caller publishes; it is never a second answer.
 *
 * The row goes through [DurableInvocationRecord], the existing owner of the
 * invocation row's identity, so this class adds no second journal surface:
 * it owns only which operation id the pin is filed under, what the row
 * records, and how a recorded row is read back. The row carries the identity
 * only, because an identity is safe to record and replay while the values
 * the definition activates are acquired again at every entry.
 */
internal class EnvironmentPin(
    private val invocationRecord: DurableInvocationRecord,
) {

    /** The head of one environment entry: the reference it resolves under, or why it cannot. */
    sealed interface EnvironmentEntryHead {
        data class Resolved(
            val effectiveReference: EnvironmentReference,
        ) : EnvironmentEntryHead

        data class Unreadable(
            val refusal: EnvironmentRefusal,
        ) : EnvironmentEntryHead
    }

    /** The operation id the pinned environment identity of one activation is filed under. */
    fun operationId(
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
    ): String = OpId(runId.value, stageIndex, stepIndex, bodyPath = parentBodyPath).format() +
        ENVIRONMENT_PIN_SUFFIX

    /** The pin row journaled for [operationId], or null when no entry pinned one yet. */
    fun read(operationId: String): DurableOperation? = invocationRecord.read(operationId)

    /**
     * The reference this entry resolves under.
     *
     * A resumed entry resolves the identity the first entry journaled, never the declared
     * reference again: the catalogue may have moved, and the run must not move with it.
     */
    fun entryHead(
        recordedPin: DurableOperation?,
        reference: EnvironmentReference,
    ): EnvironmentEntryHead =
        if (recordedPin == null) {
            EnvironmentEntryHead.Resolved(effectiveReference = reference)
        } else {
            pinnedReferenceOf(recordedPin, reference.name)?.let { EnvironmentEntryHead.Resolved(it) }
                ?: EnvironmentEntryHead.Unreadable(
                    EnvironmentRefusal.InvalidDefinition(
                        "the journaled environment identity of '${reference.name}' cannot be read, " +
                            "so this run cannot continue under a known environment",
                    ),
                )
        }

    /**
     * Journals the pin when this is the first entry, before anything is acquired.
     *
     * A crash after the row resumes under the same identity; a crash before it ran no effect
     * under any identity yet. Returns null when the identity stands pinned — journaled by
     * this entry, reused from an earlier one, or won by a concurrent entry that pinned the
     * same identity — and the conflict refusal when another entry pinned a different one.
     */
    fun ensure(
        recordedPin: DurableOperation?,
        pinOperationId: String,
        stepId: String,
        runId: RunId,
        definition: ReusableEnvironment,
    ): EnvironmentRefusal? =
        if (recordedPin != null) {
            null
        } else {
            record(pinOperationId, stepId, runId, definition.pinnedReference())
        }

    /** The pinned reference a journal row records, or null when the row records none for [expectedName]. */
    private fun pinnedReferenceOf(
        row: DurableOperation,
        expectedName: String,
    ): EnvironmentReference? {
        val params = row.input.params
        val name = params[ENVIRONMENT_PIN_NAME_KEY]?.jsonPrimitive?.contentOrNull ?: return null
        if (name != expectedName) return null
        val revision = params[ENVIRONMENT_PIN_REVISION_KEY]?.jsonPrimitive?.contentOrNull ?: return null
        val lock = params[ENVIRONMENT_PIN_LOCK_KEY]?.jsonPrimitive?.contentOrNull ?: return null
        return try {
            EnvironmentReference(
                name = name,
                revision = revision,
                lock = Digest(lock),
            )
        } catch (invalid: IllegalArgumentException) {
            null
        }
    }

    /**
     * Journals [pinned] as the identity this activation runs under, before anything is acquired.
     *
     * The row carries the identity only — a name, a revision and a lock — because an identity is
     * safe to record and replay, while the values the definition activates are acquired again at
     * every entry and never written here.
     */
    private fun record(
        pinOperationId: String,
        stepId: String,
        runId: RunId,
        pinned: EnvironmentReference,
    ): EnvironmentRefusal? {
        val input = OperationInput(
            stepId = stepId,
            params = mapOf(
                ENVIRONMENT_PIN_NAME_KEY to JsonPrimitive(pinned.name),
                ENVIRONMENT_PIN_REVISION_KEY to JsonPrimitive(requireNotNull(pinned.revision)),
                ENVIRONMENT_PIN_LOCK_KEY to JsonPrimitive(requireNotNull(pinned.lock).value),
            ),
            runId = runId.value + ENVIRONMENT_PIN_SUFFIX,
            attempt = DurableInvocationRecord.ATTEMPT,
        )
        val fingerprint = Fingerprint.compute(
            input,
            stepId,
            ReplayPolicy.RERUN,
            DurableInvocationRecord.ATTEMPT,
        )
        return try {
            invocationRecord.admit(pinOperationId, fingerprint, input, alreadyJournaled = null)
            null
        } catch (duplicate: IllegalStateException) {
            // A concurrent entry won the write; this entry continues only under the identity it pinned.
            val recorded = invocationRecord.read(pinOperationId)?.let { pinnedReferenceOf(it, pinned.name) }
            if (recorded == pinned) {
                null
            } else {
                EnvironmentRefusal.InvalidDefinition(
                    "the journaled environment identity of '${pinned.name}' was already pinned by " +
                        "another entry of this run and does not match the resolved definition",
                )
            }
        }
    }

    private companion object {
        // The namespace of the pin row, so it never occupies the operation id or the run id of a step.
        const val ENVIRONMENT_PIN_SUFFIX = "-environment-pin"
        const val ENVIRONMENT_PIN_NAME_KEY = "environmentName"
        const val ENVIRONMENT_PIN_REVISION_KEY = "revision"
        const val ENVIRONMENT_PIN_LOCK_KEY = "lock"
    }
}
