package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputReadResult
import dev.rubentxu.pipeline.v2.output.OutputRefusal
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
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
 * The guarantee: abandoning a reservation releases its range and publishes nothing.
 *
 * The capacity this serves: a writer that reserved bytes and did not use them leaves
 * neither a hole in the order nor bytes behind a commit record that never landed. The
 * committed cursor stays where it was, the segment returns to its committed length, and
 * the next reservation reuses the released range — so a cancelled append costs nothing
 * the reader can observe. Commit, by contrast, publishes exactly the written end.
 *
 * ## Why this is an integration test
 * The arithmetic of what abandon keeps is pure and covered by
 * `SegmentRotationRecoveryTest`. What is under trial here is its performance against a
 * real directory through the real store: the reservation record really is deleted, the
 * segment really is truncated, and a reader really is served only the confirmed bytes.
 * The failure case doubles the truncation port [SegmentCommit] is handed, because a
 * truncation that throws is the one way abandon can fail without releasing its range;
 * every other case runs the real [SegmentOutputStore] end to end.
 */
class SegmentCommitTest {

    @TempDir
    lateinit var root: Path

    private val stream = OutputStreamId("run/op/stdout")

    private lateinit var ownership: StreamOwnership
    private lateinit var recovery: SegmentRecovery

    @BeforeEach
    fun buildPorts() {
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
    ).also { it.recover() }

    private fun layout(): StreamLayout = ownership.layout(stream)

    private fun pageOf(result: OutputReadResult): ByteArray =
        assertInstanceOf(OutputReadResult.Page::class.java, result).page.bytes

    @Test
    fun `abandoning releases the range and does not advance the committed cursor`() {
        val store = store()
        val handle = store.open(stream)
        val confirmed = handle.reserve(5)
        confirmed.write("hello".toByteArray())
        assertEquals(5L, confirmed.commit(), "the confirmed reservation publishes its end")

        val released = handle.reserve(9)
        released.write("junk-junk".toByteArray())
        assertEquals(5L, released.base, "the second reservation starts at the confirmed end")
        assertEquals(5L, released.abandon(), "abandon returns the base it released")

        assertEquals(5L, store.committedExtent(stream), "abandon did not advance the cursor")
        assertFalse(Files.exists(layout().reservationFile), "the quota was released with the range")
        assertEquals(5L, Files.size(layout().segmentFile), "the segment kept only the confirmed bytes")
        assertArrayEquals(
            "hello".toByteArray(),
            pageOf(store.readRange(stream, 0L, 5L)),
            "the reader still serves exactly the confirmed bytes",
        )
        val pastEnd = assertInstanceOf(
            OutputReadResult.Refused::class.java,
            store.readRange(stream, 5L, 14L),
        )
        assertEquals(
            OutputRefusal.OffsetBeyondCommitted(14L, 5L),
            pastEnd.reason,
            "the abandoned bytes were never published to a reader",
        )

        val reused = handle.reserve(5)
        assertEquals(5L, reused.base, "the released range is the next reservation's base")
        reused.write("world".toByteArray())
        assertEquals(10L, reused.commit(), "reusing the range commits at its end")
        assertArrayEquals(
            "helloworld".toByteArray(),
            pageOf(store.readRange(stream, 0L, 10L)),
            "the order stayed dense across the abandoned range",
        )
    }

    @Test
    fun `abandoning on a fresh stream leaves it empty and reusable`() {
        val store = store()
        val handle = store.open(stream)

        val untouched = handle.reserve(4)
        assertEquals(0L, untouched.abandon(), "an unwritten reservation abandons to its base")
        assertEquals(0L, store.committedExtent(stream), "nothing was ever confirmed")

        val written = handle.reserve(5)
        written.write("crash".toByteArray())
        assertEquals(0L, written.abandon(), "every byte of a fresh segment is unconfirmed")
        assertFalse(Files.exists(layout().reservationFile), "no reservation survives the abandon")
        assertEquals(0L, Files.size(layout().segmentFile), "the segment returned to empty")

        val next = handle.reserve(2)
        next.write("ok".toByteArray())
        assertEquals(2L, next.commit(), "the emptied range takes the next commit")
        assertArrayEquals(
            "ok".toByteArray(),
            pageOf(store.readRange(stream, 0L, 2L)),
            "only the recommitted bytes are served",
        )
    }

    @Test
    fun `when the truncation port fails abandoning fails loudly and releases nothing`() {
        val failing = SegmentCommit(
            ownership = ownership,
            recovery = recovery,
            truncateTo = { _, _ -> throw IOException("the segment could not be truncated") },
        )
        val layout = layout()
        val reservation = failing.reserve(stream, layout, 5)
        reservation.write("hello".toByteArray())

        assertThrows(IOException::class.java) { reservation.abandon() }

        assertTrue(
            Files.exists(layout.reservationFile),
            "the reservation stands: its range was never released because the repair never ran",
        )
        assertEquals(0L, recovery.committed(layout), "nothing was published by the failed abandon")
        assertEquals(5L, Files.size(layout.segmentFile), "the segment was not half-truncated")
    }

    @Test
    fun `a closed reservation refuses further writes and a second ending`() {
        val store = store()
        val handle = store.open(stream)

        val committed = handle.reserve(5)
        committed.write("hello".toByteArray())
        committed.commit()
        assertThrows(IllegalStateException::class.java) { committed.write("x".toByteArray()) }
        assertThrows(IllegalStateException::class.java) { committed.commit() }
        assertThrows(IllegalStateException::class.java) { committed.abandon() }

        val abandoned = handle.reserve(5)
        abandoned.abandon()
        assertThrows(IllegalStateException::class.java) { abandoned.abandon() }
        assertThrows(IllegalStateException::class.java) { abandoned.commit() }
    }
}
