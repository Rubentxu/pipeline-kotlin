package dev.rubentxu.pipeline.v2.output.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * The rotation and recovery decisions, exercised without a filesystem: every input is a
 * snapshot of offsets and sizes, exactly what the store reads from disk and passes here.
 *
 * The properties are the guarantees the durable fixture cannot state at this scale. Rotation
 * is monotone in the segment length and seals the WHOLE committed length, overshoot included,
 * under the base those bytes already occupy. Recovery leaves the readable end exactly at the
 * committed offset when the segment ran long, and repairs nothing when the commit record ran
 * ahead of the payload. The seeded loops state those as relations over the inputs rather than
 * as sampled examples, and the seed is fixed so a failure reproduces byte for byte.
 */
class SegmentRotationRecoveryTest {

    /** Fixed seed: the loops below are deterministic and a red run names the same cases. */
    private val random = Random(1185)

    // --- rotation: when -------------------------------------------------------

    @Test
    fun `below the ceiling the current segment is kept`() {
        assertEquals(
            SegmentRotation.KeepCurrentSegment,
            decideSegmentRotation(committed = 1999L, currentBase = 1000L, segmentMaxBytes = 1000L),
        )
        assertEquals(
            SegmentRotation.KeepCurrentSegment,
            decideSegmentRotation(committed = 1000L, currentBase = 1000L, segmentMaxBytes = 1000L),
        )
    }

    @Test
    fun `at the ceiling the segment rotates with its exact length`() {
        assertEquals(
            SegmentRotation.Rotate(1000L),
            decideSegmentRotation(committed = 2000L, currentBase = 1000L, segmentMaxBytes = 1000L),
        )
    }

    @Test
    fun `above the ceiling the sealed length is the whole segment, not the ceiling`() {
        // A reservation can commit past the ceiling in one commit. Splitting at the ceiling
        // would leave committed bytes in the new segment under a base they do not occupy.
        assertEquals(
            SegmentRotation.Rotate(1500L),
            decideSegmentRotation(committed = 2500L, currentBase = 1000L, segmentMaxBytes = 1000L),
        )
    }

    @Test
    fun `a committed offset at or behind the current base rotates nothing`() {
        assertEquals(
            SegmentRotation.KeepCurrentSegment,
            decideSegmentRotation(committed = 900L, currentBase = 1000L, segmentMaxBytes = 10L),
        )
    }

    @Test
    fun `rotation is decided by length alone, monotone, over random snapshots`() {
        repeat(1000) {
            val base = random.nextLong(0L, 1_000_000L)
            val length = random.nextLong(0L, 2_000_000L)
            val ceiling = random.nextLong(1L, 2_000_000L)
            val decision = decideSegmentRotation(base + length, base, ceiling)
            if (length >= ceiling) {
                assertEquals(SegmentRotation.Rotate(length), decision)
            } else {
                assertEquals(SegmentRotation.KeepCurrentSegment, decision)
            }
            // Monotonicity, stated directly: a longer segment never un-rotates.
            val longer = decideSegmentRotation(base + length + ceiling, base, ceiling)
            assertTrue(longer is SegmentRotation.Rotate)
        }
    }

    @Test
    fun `a non positive ceiling and negative offsets are refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            decideSegmentRotation(committed = 10L, currentBase = 0L, segmentMaxBytes = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decideSegmentRotation(committed = -1L, currentBase = 0L, segmentMaxBytes = 10L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decideSegmentRotation(committed = 10L, currentBase = -1L, segmentMaxBytes = 10L)
        }
    }

    // --- recovery: what the repair is ------------------------------------------

    @Test
    fun `bytes past the committed end are released down to the committed length in the segment`() {
        // Sealed up to 1000, committed 1500, but the crashed writer left 800 bytes in the
        // current segment: 300 of them were never acknowledged.
        val decision = decideSegmentRecovery(committed = 1500L, currentBase = 1000L, onDiskBytes = 800L)
        assertEquals(500L, decision.truncateToBytes)
        assertEquals(300L, decision.releasedBytes)
        assertEquals(0L, decision.unbackedBytes)
        // After the truncation the readable end is the committed offset: nothing committed
        // is lost, and nothing uncommitted survives.
        assertEquals(decision.run { 1000L + truncateToBytes!! }, 1500L)
    }

    @Test
    fun `a segment ending exactly at the committed end is left alone`() {
        val decision = decideSegmentRecovery(committed = 1500L, currentBase = 1000L, onDiskBytes = 500L)
        assertNull(decision.truncateToBytes)
        assertEquals(0L, decision.releasedBytes)
        assertEquals(0L, decision.unbackedBytes)
    }

    @Test
    fun `a commit record ahead of the payload is reported unbacked and repaired never`() {
        val decision = decideSegmentRecovery(committed = 2000L, currentBase = 1000L, onDiskBytes = 500L)
        assertNull(decision.truncateToBytes)
        assertEquals(0L, decision.releasedBytes)
        assertEquals(500L, decision.unbackedBytes)
    }

    @Test
    fun `nothing on disk with something committed is wholly unbacked`() {
        val decision = decideSegmentRecovery(committed = 700L, currentBase = 200L, onDiskBytes = 0L)
        assertNull(decision.truncateToBytes)
        assertEquals(500L, decision.unbackedBytes)
    }

    @Test
    fun `the recovery relations hold over random snapshots`() {
        repeat(1000) {
            val base = random.nextLong(0L, 1_000_000L)
            val inSegment = random.nextLong(0L, 1_000_000L)
            val committed = base + inSegment
            val onDisk = random.nextLong(0L, 2_000_000L)
            val readableEnd = base + onDisk
            val decision = decideSegmentRecovery(committed, base, onDisk)

            assertEquals(maxOf(0L, readableEnd - committed), decision.releasedBytes)
            assertEquals(maxOf(0L, committed - readableEnd), decision.unbackedBytes)
            assertTrue(decision.releasedBytes == 0L || decision.unbackedBytes == 0L)
            if (decision.releasedBytes > 0L) {
                // Range invariant: the keep-size is the committed length in the segment,
                // within the file, and lands the readable end exactly on the commit.
                assertEquals(inSegment, decision.truncateToBytes)
                assertTrue(decision.truncateToBytes in 0L..onDisk)
                assertEquals(onDisk, decision.truncateToBytes!! + decision.releasedBytes)
            } else {
                assertNull(decision.truncateToBytes)
            }
        }
    }

    @Test
    fun `after a crash the kept prefix is the committed one and the range is reusable`() {
        // The restart shape: sealed segments cover [0, base), the commit says `committed`,
        // and a writer that died before committing left onDisk bytes behind. Recovery must
        // keep [0, committed) contiguous — never a hole, never an unacknowledged byte — so
        // the next reservation starts exactly at committed.
        repeat(1000) {
            val base = random.nextLong(0L, 1_000_000L)
            val inSegment = random.nextLong(0L, 1_000_000L)
            val committed = base + inSegment
            val crashedTail = random.nextLong(0L, 1_000_000L)
            val decision = decideSegmentRecovery(committed, base, inSegment + crashedTail)
            val kept = decision.truncateToBytes ?: (inSegment + crashedTail)
            // No hole and no invention: sealed [0, base) plus kept [base, committed) is the
            // whole committed prefix, and a crashed tail is dropped to inSegment exactly.
            assertEquals(committed, base + kept)
            assertEquals(inSegment, kept)
        }
    }

    @Test
    fun `a committed offset behind the current base and negative extents are refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            decideSegmentRecovery(committed = 900L, currentBase = 1000L, onDiskBytes = 10L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decideSegmentRecovery(committed = -1L, currentBase = 0L, onDiskBytes = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decideSegmentRecovery(committed = 10L, currentBase = 0L, onDiskBytes = -1L)
        }
    }

    // --- the reservation range ---------------------------------------------------

    @Test
    fun `the reservation limit extends past the larger of the request and the default`() {
        assertEquals(1064L, reservationLimit(1000L, 10L, 64L))
        assertEquals(1200L, reservationLimit(1000L, 200L, 64L))
        repeat(1000) {
            val base = random.nextLong(0L, 1_000_000L)
            val minimum = random.nextLong(0L, 1_000_000L)
            val default = random.nextLong(1L, 1_000_000L)
            val limit = reservationLimit(base, minimum, default)
            assertEquals(base + maxOf(minimum, default), limit)
            assertTrue(limit > base)
        }
    }

    @Test
    fun `abandon keeps exactly the bytes committed in the segment when the reservation began`() {
        assertEquals(300L, segmentBytesKeptOnAbandon(committedBase = 500L, segmentBase = 200L))
        // The reservation began right after a rotation: nothing of the new segment was
        // committed when it began, so nothing is kept.
        assertEquals(0L, segmentBytesKeptOnAbandon(committedBase = 500L, segmentBase = 500L))
        repeat(1000) {
            val committedBase = random.nextLong(0L, 1_000_000L)
            val segmentBase = random.nextLong(0L, 1_000_000L)
            assertEquals(
                maxOf(0L, committedBase - segmentBase),
                segmentBytesKeptOnAbandon(committedBase, segmentBase),
            )
        }
    }
}
