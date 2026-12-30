package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputReadResult
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The guarantee: after a crash, only the last confirmed end is published.
 *
 * The capacity this serves: a reader never observes a byte no commit record confirmed.
 * Recovery reads a stream's layout and its commit record into one [RecoveredExtent],
 * truncates whatever runs past the confirmed end, releases the outstanding reservation,
 * and reports a commit record ahead of its payload as unbacked instead of repairing it
 * by fabrication. A stream a live writer owns is counted from a read-only extent and
 * left byte-for-byte alone.
 *
 * ## Why this is an integration test
 * The arithmetic — how much tail to drop, how much is unbacked — is pure and covered by
 * `SegmentRotationRecoveryTest`. What is under trial here is its performance against a
 * real directory: the segment file really is truncated, the reservation really is
 * deleted only after the repair, and a fresh store over the crashed directory really
 * serves only the confirmed bytes. The exclusion and truncation ports are doubled where
 * the case is a refusal or a failure (a live writer, a truncation that throws); the
 * crash case runs the real [SegmentOutputStore] end to end.
 */
class SegmentRecoveryTest {

    @TempDir
    lateinit var root: Path

    private val stream = OutputStreamId("run/op/stdout")

    private lateinit var ownership: StreamOwnership
    private lateinit var recovery: SegmentRecovery

    @BeforeEach
    fun buildRecovery() {
        ownership = StreamOwnership(root, StreamLocks())
        recovery = SegmentRecovery(ownership)
    }

    /** A pin consult that holds nothing: the world outside the store, faked as such. */
    private fun store(): SegmentOutputStore = SegmentOutputStore(
        root = root,
        pinConsult = object : DirectoryPinConsult {
            override fun pinsOfDirectory(directoryName: String): DirectoryPinAnswer =
                DirectoryPinAnswer.Answered(emptyList())
        },
    )

    private fun layout(): StreamLayout = ownership.layout(stream)

    /** Take the exclusion unconditionally: the port double for a stream with no live writer. */
    private val alwaysOwned: (StreamLayout, () -> Unit) -> Boolean = { _, block ->
        block()
        true
    }

    @Test
    fun `after a crash only the last confirmed end is published`() {
        val confirmed = "hello".toByteArray()
        val crashed = store().also { it.recover() }
        val reservation = crashed.open(stream).reserve(confirmed.size)
        reservation.write(confirmed)
        reservation.commit()

        // The crash: bytes reached the segment and a reservation was left outstanding,
        // but no commit record ever confirmed them.
        val layout = layout()
        Files.write(layout.segmentFile, "junk-tail".toByteArray(), StandardOpenOption.APPEND)
        Files.writeString(layout.reservationFile, "5|65541\n")

        val report = store().recover()

        assertEquals(1, report.streamsReconciled, "the crashed stream was reconciled")
        assertEquals(0, report.streamsOwned, "no live writer held the crashed stream")
        assertEquals(5L, report.committedBytes, "the confirmed end is what the record confirmed")
        assertEquals(9L, report.bytesReleased, "the unconfirmed tail was released")
        assertEquals(1, report.reservationsReleased, "the outstanding reservation was released")
        assertEquals(0L, report.bytesUnbacked, "the payload backed every confirmed byte")

        val reopened = store().also { it.recover() }
        assertEquals(5L, reopened.committedExtent(stream), "only the confirmed end is published")
        val page = assertInstanceOf(OutputReadResult.Page::class.java, reopened.readRange(stream, 0L, 5L))
        assertArrayEquals(confirmed, page.page.bytes, "the reader serves the confirmed bytes and no more")
        assertEquals(5L, Files.size(layout.segmentFile), "the tail is gone from the segment file")
        assertFalse(Files.exists(layout.reservationFile), "the reservation file was released")

        val second = reopened.recover()
        assertEquals(0L, second.bytesReleased, "a second recovery has nothing left to release")
        assertEquals(0, second.reservationsReleased, "a second recovery releases no reservation twice")
        assertEquals(5L, second.committedBytes, "the confirmed end is stable across recoveries")
    }

    @Test
    fun `a stream held by a live writer is counted and left alone`() {
        val layout = layout()
        Files.createDirectories(layout.streamDir)
        Files.write(layout.segmentFile, "hellojunk!".toByteArray())
        Files.writeString(layout.commitFile, "5\n")
        Files.writeString(layout.reservationFile, "5|100\n")
        val truncations = mutableListOf<Pair<Path, Long>>()

        val totals = recovery.recoverAll(
            withExclusiveOwnership = { _, _ -> false },
            truncateTo = { file, size -> truncations.add(file to size) },
        )

        assertEquals(0, totals.streamsReconciled, "nothing was reconciled under a live writer")
        assertEquals(1, totals.streamsOwnedByLiveWriter, "the held stream is reported as owned")
        assertEquals(5L, totals.committedBytes, "its confirmed end still counts")
        assertEquals(0L, totals.bytesReleased, "a held stream releases nothing")
        assertTrue(truncations.isEmpty(), "no truncation was even attempted on the held stream")
        assertEquals(10L, Files.size(layout.segmentFile), "the live writer's bytes are untouched")
        assertTrue(Files.exists(layout.reservationFile), "the live reservation stands")

        val extent = recovery.extent(layout)
        assertEquals(5L, extent.committedOffset, "the read-only extent names the confirmed end")
        assertEquals(10L, extent.currentSegmentBytes, "and the bytes actually on disk, kept apart")
        assertFalse(extent.reconciled, "a read-only extent is not a reconciliation")
    }

    @Test
    fun `a failed truncation releases no reservation and fails loudly`() {
        val layout = layout()
        Files.createDirectories(layout.streamDir)
        Files.write(layout.segmentFile, "hellojunk!".toByteArray())
        Files.writeString(layout.commitFile, "5\n")
        Files.writeString(layout.reservationFile, "5|100\n")

        assertThrows(IOException::class.java) {
            recovery.recoverAll(
                withExclusiveOwnership = alwaysOwned,
                truncateTo = { _, _ -> throw IOException("the segment could not be truncated") },
            )
        }

        assertTrue(
            Files.exists(layout.reservationFile),
            "the reservation stands: the repair never completed, so its range was never released",
        )
        assertEquals(10L, Files.size(layout.segmentFile), "the segment was not half-repaired")
    }

    @Test
    fun `a commit record ahead of its payload is reported unbacked and never fabricated`() {
        val layout = layout()
        Files.createDirectories(layout.streamDir)
        Files.write(layout.segmentFile, ByteArray(40) { 'a'.code.toByte() })
        Files.writeString(layout.commitFile, "100\n")
        val truncations = mutableListOf<Pair<Path, Long>>()

        val extent = recovery.extent(layout)

        assertEquals(100L, extent.committedOffset, "the record claims one hundred bytes")
        assertEquals(40L, extent.currentSegmentBytes, "the payload holds forty")
        assertEquals(60L, extent.unbackedBytes, "the shortfall is reported, not hidden")
        assertEquals(0L, extent.releasedBytes, "nothing past the confirmed end exists to release")

        val totals = recovery.recoverAll(
            withExclusiveOwnership = alwaysOwned,
            truncateTo = { file, size -> truncations.add(file to size) },
        )

        assertEquals(60L, totals.bytesUnbacked, "the pass totals carry the shortfall")
        assertEquals(0L, totals.bytesReleased, "the pass released nothing it could not confirm")
        assertTrue(truncations.isEmpty(), "an unbacked stream is never truncated to invent its bytes")
        assertEquals(40L, Files.size(layout.segmentFile), "the payload is left exactly as found")
    }

    @Test
    fun `reconcile truncates to the committed length inside the current segment`() {
        val layout = layout()
        Files.createDirectories(layout.streamDir)
        Files.createDirectories(layout.sealedDir)
        Files.writeString(layout.sealedDir.resolve(SegmentReader.sealedName(0L, 1000L)), "sealed")
        Files.write(layout.segmentFile, ByteArray(800) { 'b'.code.toByte() })
        Files.writeString(layout.commitFile, "1500\n")
        val truncations = mutableListOf<Pair<Path, Long>>()

        val extent = recovery.reconcile(layout) { file, size -> truncations.add(file to size) }

        assertEquals(1000L, extent.currentSegmentBase, "the sealed segment sets the current base")
        assertEquals(1500L, extent.committedOffset, "the global confirmed end is unchanged by rotation")
        assertEquals(300L, extent.releasedBytes, "the tail past the confirmed end is released")
        assertEquals(
            listOf(layout.segmentFile to 500L),
            truncations,
            "the segment keeps exactly its committed length: 1500 confirmed minus 1000 sealed",
        )
        assertTrue(extent.reconciled, "the owning pass reconciled this stream")
    }

    @Test
    fun `the commit record is written whole and read back`() {
        val layout = layout()
        Files.createDirectories(layout.streamDir)

        recovery.writeCommit(layout, 42L)

        assertEquals("42\n", Files.readString(layout.commitFile), "the record holds the whole offset")
        assertEquals(42L, recovery.committed(layout), "and reads back as the same confirmed end")
        assertEquals(0L, recovery.committed(ownership.layout(OutputStreamId("run/op/stderr"))),
            "a stream that never committed has no confirmed end")
    }

    @Test
    fun `a corrupt commit record is a loud failure and never a rewind to zero`() {
        val layout = layout()
        Files.createDirectories(layout.streamDir)
        Files.write(layout.segmentFile, "hello".toByteArray())
        Files.writeString(layout.commitFile, "not-a-number\n")

        assertThrows(IOException::class.java) { recovery.committed(layout) }
        assertEquals(5L, Files.size(layout.segmentFile), "nothing was truncated against an unreadable record")
    }
}
