package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.step.DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS
import dev.rubentxu.pipeline.v2.domain.step.DEFAULT_WAIT_UNTIL_MAX_BACKOFF_MS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The construction of the block steps from their already-read facts.
 *
 * ## The guarantee under trial
 *
 * Every factory builds the step its direct constructor builds, field for
 * field, defaults included, and the children a body declared are carried
 * in the same nesting and order — for a timeout, a lock and a retry
 * alike. The one construction rule those steps carry — a slot does not
 * name a blank address — is refused with the same message through the
 * factory, through the direct constructor and through the rule itself.
 * A fact a consumer refuses later is carried as supplied: an unknown
 * timeout unit stays for the compilation to refuse, and a lock that asks
 * to skip and to wait at once stays for its typed input to refuse, so
 * this construction adds no earlier or second refusal.
 *
 * ## Why the instrument is this cheap
 *
 * A step is plain data: the rows build steps and read them back, with no
 * store, no file and no clock. The expected values are written as direct
 * constructions, so the table compares the moved construction against
 * the shape that was there before it moved.
 */
class BlockContractTest {

    private val body = listOf<StepSpec>(StepSpec.Echo("inside"))
    private val inner = StepSpec.Echo("inside")

    @Test
    fun `each factory builds the step its direct constructor builds`() {
        assertEquals(StepSpec.Pwd(tmp = false), BlockContract.pwd())
        assertEquals(StepSpec.Pwd(tmp = true), BlockContract.pwd(tmp = true))
        assertEquals(StepSpec.Load(path = "other.pipeline.kts"), BlockContract.load(path = "other.pipeline.kts"))
        assertEquals(
            StepSpec.WaitUntilBlock(
                initialRecurrencePeriod = DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS,
                maxBackoffMs = DEFAULT_WAIT_UNTIL_MAX_BACKOFF_MS,
                body = body,
            ),
            BlockContract.waitUntil(body = body),
        )
        assertEquals(
            StepSpec.WaitUntilBlock(initialRecurrencePeriod = 10, maxBackoffMs = 90, body = body),
            BlockContract.waitUntil(initialRecurrencePeriod = 10, maxBackoffMs = 90, body = body),
        )
        assertEquals(StepSpec.Timestamps(steps = body), BlockContract.timestamps(steps = body))
        assertEquals(
            StepSpec.AnsiColor(colorMapName = "xterm", steps = body),
            BlockContract.ansiColor(steps = body),
        )
        assertEquals(
            StepSpec.AnsiColor(colorMapName = "plain", steps = body),
            BlockContract.ansiColor(colorMapName = "plain", steps = body),
        )
        assertEquals(
            StepSpec.NodeNoOp(label = null, steps = body),
            BlockContract.nodeNoOp(steps = body),
        )
        assertEquals(
            StepSpec.NodeNoOp(label = "linux", steps = body),
            BlockContract.nodeNoOp(label = "linux", steps = body),
        )
        assertEquals(StepSpec.Milestone(ordinal = 2, label = null), BlockContract.milestone(ordinal = 2))
        assertEquals(
            StepSpec.Milestone(ordinal = 2, label = "built"),
            BlockContract.milestone(ordinal = 2, label = "built"),
        )
        assertEquals(
            StepSpec.TimeoutBlock(time = 5, unit = "MINUTES", steps = body),
            BlockContract.timeout(time = 5, unit = "MINUTES", steps = body),
        )
        assertEquals(
            StepSpec.RetryBlock(count = 3, conditions = null, steps = body),
            BlockContract.retry(count = 3, steps = body),
        )
        assertEquals(
            StepSpec.RetryBlock(count = 3, conditions = listOf("failure"), steps = body),
            BlockContract.retry(count = 3, conditions = listOf("failure"), steps = body),
        )
        assertEquals(
            StepSpec.Slot(slotName = "build", step = inner),
            BlockContract.slot(slotName = "build", step = inner),
        )
        assertEquals(
            StepSpec.Lock(resource = "deploy", timeoutSeconds = null, reason = null, skipIfLocked = false, steps = body),
            BlockContract.lock(resource = "deploy", steps = body),
        )
        assertEquals(
            StepSpec.Lock(resource = "deploy", timeoutSeconds = 30, reason = "serial", skipIfLocked = false, steps = body),
            BlockContract.lock(resource = "deploy", timeoutSeconds = 30, reason = "serial", steps = body),
        )
    }

    @Test
    fun `the unix classification factory builds the step it names`() {
        val built = BlockContract.isUnix()
        assertEquals(StepSpec.IsUnix::class, built::class)
        assertEquals("isUnix", built.name)
        assertEquals("isUnix", built.type)
    }

    @Test
    fun `timeout lock and retry preserve nesting and order`() {
        val ordered = listOf<StepSpec>(StepSpec.Echo("first"), StepSpec.Echo("second"), StepSpec.Echo("third"))
        val nested = BlockContract.timeout(
            time = 1,
            unit = "HOURS",
            steps = listOf(
                BlockContract.retry(count = 2, steps = ordered),
                BlockContract.lock(resource = "deploy", steps = ordered),
            ),
        )
        assertEquals(
            StepSpec.TimeoutBlock(
                time = 1,
                unit = "HOURS",
                steps = listOf(
                    StepSpec.RetryBlock(count = 2, conditions = null, steps = ordered),
                    StepSpec.Lock(resource = "deploy", steps = ordered),
                ),
            ),
            nested,
        )
        assertEquals(listOf("retry", "lock"), nested.steps.map { it.name })
        val retry = nested.steps[0] as StepSpec.RetryBlock
        assertEquals(listOf("first", "second", "third"), retry.steps.map { (it as StepSpec.Echo).text })
        val lock = nested.steps[1] as StepSpec.Lock
        assertEquals(listOf("first", "second", "third"), lock.steps.map { (it as StepSpec.Echo).text })
    }

    @Test
    fun `a slot with a blank name is refused naming the rule, by every path`() {
        val byFactory = assertThrows(IllegalArgumentException::class.java) {
            BlockContract.slot(slotName = " ", step = inner)
        }
        val byConstructor = assertThrows(IllegalArgumentException::class.java) {
            StepSpec.Slot(slotName = " ", step = inner)
        }
        val byRule = assertThrows(IllegalArgumentException::class.java) {
            BlockContract.requireSlotName(" ")
        }
        assertEquals("StepSpec.Slot.slotName must not be blank", byFactory.message)
        assertEquals("StepSpec.Slot.slotName must not be blank", byConstructor.message)
        assertEquals("StepSpec.Slot.slotName must not be blank", byRule.message)
    }

    @Test
    fun `a fact a consumer refuses later is carried as supplied`() {
        assertEquals(
            StepSpec.TimeoutBlock(time = 1, unit = "FORTNIGHTS", steps = body),
            BlockContract.timeout(time = 1, unit = "FORTNIGHTS", steps = body),
        )
        assertEquals(
            StepSpec.Lock(resource = "deploy", timeoutSeconds = 5, skipIfLocked = true, steps = body),
            BlockContract.lock(resource = "deploy", timeoutSeconds = 5, skipIfLocked = true, steps = body),
        )
        assertEquals(
            StepSpec.WaitUntilBlock(body = emptyList()),
            BlockContract.waitUntil(),
        )
    }
}
