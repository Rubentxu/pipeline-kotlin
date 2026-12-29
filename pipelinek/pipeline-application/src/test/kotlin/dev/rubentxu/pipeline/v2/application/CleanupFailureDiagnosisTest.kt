package dev.rubentxu.pipeline.v2.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The bounded retention of the cleanup diagnoses, and who may ask after them.
 *
 * ## The guarantee under trial
 *
 * A closing that absorbs a failure is diagnosed once — the step that failed
 * and the kind of failure — and the diagnosis is retained for a reader to
 * ask after without the service remembering every failure it ever
 * absorbed. The retention holds the newest diagnoses up to its capacity;
 * every diagnosis a newer one displaces is counted, so retained plus
 * discarded is every diagnosis ever recorded. The sink is told each one
 * as it is recorded, retained or not, and a sink that fails is absorbed:
 * the diagnosis is already retained, and the closing goes on.
 *
 * ## The capacity this serves
 *
 * The service is a long-lived process. A closing step that fails on every
 * run — a broker that cannot be closed, a slot that cannot be given back
 * — would otherwise grow the diagnosis of the service without bound for
 * the whole of its life, next to the runs it exists to supervise.
 *
 * ## Why this instrument
 *
 * The retention is a pure, in-memory decision over the failures handed to
 * it: no store, no threads of the product, no clock. The cheapest
 * instrument that can fail is the retention itself, filled past its
 * capacity, read by concurrent readers while a sink that always fails is
 * told every recording.
 */
class CleanupFailureDiagnosisTest {

    @Test
    fun `repeated failures fill the retention, displace the oldest and are counted`() {
        val told = mutableListOf<CleanupFailure>()
        val log = CleanupFailureLog(capacity = 4) { failure -> told += failure }

        repeat(10) { index ->
            log.record(CleanupFailure(operation = "op-$index", kind = "IllegalStateException"))
        }

        val diagnosis = log.snapshot()
        assertEquals(4, diagnosis.retained.size, "the retention never exceeds its capacity")
        assertEquals(
            listOf("op-6", "op-7", "op-8", "op-9"),
            diagnosis.retained.map { it.operation },
            "the newest diagnoses are the ones retained, in absorption order",
        )
        assertEquals(6L, diagnosis.discarded, "every displaced diagnosis is counted")
        assertEquals(
            listOf("op-0", "op-1", "op-2", "op-3", "op-4", "op-5", "op-6", "op-7", "op-8", "op-9"),
            told.map { it.operation },
            "the sink is told every diagnosis, retained or displaced",
        )
    }

    @Test
    fun `nothing is discarded until the retention is full`() {
        val log = CleanupFailureLog(capacity = 4) {}

        repeat(4) { index ->
            log.record(CleanupFailure(operation = "op-$index", kind = "IllegalStateException"))
        }

        val diagnosis = log.snapshot()
        assertEquals(4, diagnosis.retained.size, "a full retention is not yet a displacing one")
        assertEquals(0L, diagnosis.discarded, "nothing made room for anything else")
    }

    @Test
    fun `a retention that holds nothing is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            CleanupFailureLog(capacity = 0) {}
        }
    }
}
