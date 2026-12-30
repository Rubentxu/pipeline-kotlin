package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DurableOperation
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationInput
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.durable.RerunOperation
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import dev.rubentxu.pipeline.v2.events.durable.InMemoryOperationJournal
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf

/**
 * The environment pin at its own seam.
 *
 * The claim under trial is the pin lifecycle: the first entry journals the
 * resolved identity and a re-entry resolves that identity instead of the
 * declared reference, so a catalogue that moved cannot change the
 * environment a resumed run continues with. A row that records no readable
 * identity for the asked name refuses by name, and a concurrent entry that
 * won the pin write either carries the same identity — this entry continues
 * under it — or a different one, which conflicts.
 */
class EnvironmentPinTest {

    private val journal = InMemoryOperationJournal(FixedClock)

    private fun pinOver(journal: OperationJournal): EnvironmentPin =
        EnvironmentPin(DurableInvocationRecord(journal))

    private val revisionOne = ReusableEnvironment(
        name = ENVIRONMENT_NAME,
        revision = "1",
        variables = EnvironmentSpec(mapOf("TARGET" to "staging")),
    )

    private val revisionTwo = ReusableEnvironment(
        name = ENVIRONMENT_NAME,
        revision = "2",
        variables = EnvironmentSpec(mapOf("TARGET" to "production")),
    )

    private val declared = EnvironmentReference(name = ENVIRONMENT_NAME)

    @Test
    fun `the first entry journals the pin and a re-entry resolves the pinned revision`() {
        val pin = pinOver(journal)
        val operationId = pin.operationId(RUN_ID, stageIndex = 0, stepIndex = 0, parentBodyPath = emptyList())

        assertEquals(PIN_OPERATION_ID, operationId)
        assertNull(pin.read(operationId))
        val firstHead = pin.entryHead(recordedPin = null, reference = declared)
        assertEquals(
            declared,
            assertInstanceOf<EnvironmentPin.EnvironmentEntryHead.Resolved>(firstHead).effectiveReference,
            "with no row journaled the entry resolves under the declared reference",
        )

        assertNull(pin.ensure(null, operationId, STEP_ID, RUN_ID, revisionOne))
        val row = journal.get(PIN_OPERATION_ID, DurableInvocationRecord.ATTEMPT)
        assertNotNull(row, "the first entry journaled the effective identity")
        val params = row!!.input.params
        assertEquals(ENVIRONMENT_NAME, params["environmentName"]?.jsonPrimitive?.contentOrNull)
        assertEquals("1", params["revision"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
            revisionOne.lockDigest().value,
            params["lock"]?.jsonPrimitive?.contentOrNull,
            "the pin records the lock of the resolved definition",
        )

        val resumedPin = pinOver(journal)
        val recorded = resumedPin.read(operationId)
        assertNotNull(recorded)
        val head = resumedPin.entryHead(recorded, declared)
        assertEquals(
            revisionOne.pinnedReference(),
            assertInstanceOf<EnvironmentPin.EnvironmentEntryHead.Resolved>(head).effectiveReference,
            "the re-entry resolves the journaled identity, not the declared name-only reference",
        )
        assertNull(
            resumedPin.ensure(recorded, operationId, STEP_ID, RUN_ID, revisionTwo),
            "a re-entry under an existing pin has nothing left to journal",
        )
        assertEquals(
            "1",
            journal.get(PIN_OPERATION_ID, DurableInvocationRecord.ATTEMPT)?.input
                ?.params?.get("revision")?.jsonPrimitive?.contentOrNull,
            "the re-entry did not rewrite the pinned revision under the moved catalogue",
        )
    }

    @Test
    fun `a pin row recorded for another environment refuses the entry by name`() {
        val pin = pinOver(journal)
        val operationId = pin.operationId(RUN_ID, stageIndex = 0, stepIndex = 0, parentBodyPath = emptyList())
        assertNull(pin.ensure(null, operationId, STEP_ID, RUN_ID, revisionOne))
        val recorded = pin.read(operationId)

        val head = pin.entryHead(recorded, EnvironmentReference(name = "other-env"))

        val unreadable = assertInstanceOf<EnvironmentPin.EnvironmentEntryHead.Unreadable>(head)
        assertInstanceOf<EnvironmentRefusal.InvalidDefinition>(unreadable.refusal)
        assertTrue(
            unreadable.refusal.message.contains("other-env") &&
                unreadable.refusal.message.contains("cannot be read"),
            "the refusal names the environment whose identity cannot be read: ${unreadable.refusal.message}",
        )
    }

    @Test
    fun `a concurrent entry that pinned the same identity lets this entry continue`() {
        val pin = pinOver(RacingJournal(winnerRow(revisionOne)))

        val refusal = pin.ensure(null, PIN_OPERATION_ID, STEP_ID, RUN_ID, revisionOne)

        assertNull(refusal, "the identity this entry pinned is the identity the winner journaled")
    }

    @Test
    fun `a concurrent entry that pinned a different identity conflicts`() {
        val pin = pinOver(RacingJournal(winnerRow(revisionTwo)))

        val refusal = pin.ensure(null, PIN_OPERATION_ID, STEP_ID, RUN_ID, revisionOne)

        val conflict = assertInstanceOf<EnvironmentRefusal.InvalidDefinition>(refusal)
        assertTrue(
            conflict.message.contains(ENVIRONMENT_NAME) && conflict.message.contains("already pinned"),
            "the conflict names the environment and the winning entry: ${conflict.message}",
        )
    }

    /** The row a concurrent entry journaled first, in the exact shape the pin reads back. */
    private fun winnerRow(definition: ReusableEnvironment): RerunOperation {
        val pinned = definition.pinnedReference()
        val input = OperationInput(
            stepId = STEP_ID,
            params = mapOf(
                "environmentName" to JsonPrimitive(pinned.name),
                "revision" to JsonPrimitive(requireNotNull(pinned.revision)),
                "lock" to JsonPrimitive(requireNotNull(pinned.lock).value),
            ),
            runId = RUN_ID.value + "-environment-pin",
            attempt = DurableInvocationRecord.ATTEMPT,
        )
        val fingerprint = Fingerprint.compute(
            input,
            STEP_ID,
            ReplayPolicy.RERUN,
            DurableInvocationRecord.ATTEMPT,
        )
        return RerunOperation(
            id = PIN_OPERATION_ID,
            fingerprint = fingerprint,
            input = input,
            output = null,
            status = OperationStatus.PENDING,
            attempt = DurableInvocationRecord.ATTEMPT,
        )
    }

    /**
     * The port double for a lost pin race: the write always discovers the
     * winner's row already there, and reads answer with that row.
     */
    private class RacingJournal(
        private val winner: DurableOperation,
    ) : OperationJournal {
        override fun append(op: DurableOperation, deadlineMs: Long?) = Unit

        override fun get(opId: String): DurableOperation? = winner.takeIf { it.id == opId }

        override fun get(opId: String, attempt: Int): DurableOperation? = winner.takeIf { it.id == opId }

        override fun listForRun(runId: String): List<DurableOperation> = emptyList()

        override fun getDeadlineMs(opId: String, attempt: Int): Long? = null

        override fun getEndedAt(opId: String, attempt: Int): Long? = null

        override fun getStartedAt(opId: String, attempt: Int): Long? = null

        override fun beginOperation(
            opId: String,
            attempt: Int,
            fingerprint: String,
            inputJson: String,
            deadlineMs: Long?,
        ) {
            throw IllegalStateException("a concurrent entry already pinned this operation")
        }
    }

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(1_700_000_000_000L)
    }

    private companion object {
        const val ENVIRONMENT_NAME = "java-deploy"
        const val STEP_ID = "core.withEnvironment"
        const val PIN_OPERATION_ID = "run-1-s0-0-environment-pin"
        val RUN_ID = RunId("run-1")
    }
}
