package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputCursor
import dev.rubentxu.pipeline.v2.output.OutputRefusal
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Resolving a requested range against the committed extent, without a filesystem: the pure
 * half of a read. The cases are the published contract's own sample — a historical range, its
 * boundary neighbours and the malformed shapes — stated against the component that now owns
 * the translation, so a change to the translation is answered here and not by a round trip.
 */
class OutputRangeTest {

    private val stream = OutputStreamId("run:stdout")
    private val otherStream = OutputStreamId("run:stderr")

    /** An extent of one hundred committed bytes, the current segment starting at sixty. */
    private val extent = RangeExtent(committedEnd = 100L, currentBase = 60L)

    // --- the request's own shape, before any extent is consulted ---------------

    @Test
    fun `a well-formed explicit request carries no refusal`() {
        assertNull(OutputRange.explicitRequestRefusal(0L, 10L))
        assertNull(OutputRange.explicitRequestRefusal(90L, 100L))
    }

    @Test
    fun `an explicit request starting before the stream is an invalid range`() {
        assertEquals(
            OutputRefusal.InvalidRange(-1L, 10L),
            OutputRange.explicitRequestRefusal(-1L, 10L),
        )
    }

    @Test
    fun `an explicit request whose end does not pass its start is an invalid range`() {
        assertEquals(
            OutputRefusal.InvalidRange(10L, 10L),
            OutputRange.explicitRequestRefusal(10L, 10L),
        )
        assertEquals(
            OutputRefusal.InvalidRange(10L, 9L),
            OutputRange.explicitRequestRefusal(10L, 9L),
        )
    }

    @Test
    fun `a well-formed cursor request carries no refusal`() {
        assertNull(
            OutputRange.cursorRequestRefusal(stream, OutputCursor(stream, 10L), maxBytes = 5),
        )
    }

    @Test
    fun `a cursor request without a positive size is an invalid range at the cursor`() {
        val cursor = OutputCursor(stream, 10L)

        assertEquals(
            OutputRefusal.InvalidRange(10L, 10L),
            OutputRange.cursorRequestRefusal(stream, cursor, maxBytes = 0),
        )
        assertEquals(
            OutputRefusal.InvalidRange(10L, 10L),
            OutputRange.cursorRequestRefusal(stream, cursor, maxBytes = -3),
        )
    }

    @Test
    fun `a cursor naming another stream is a foreign stream refusal`() {
        assertEquals(
            OutputRefusal.ForeignStream(expected = stream, actual = otherStream),
            OutputRange.cursorRequestRefusal(
                stream,
                OutputCursor(otherStream, 10L),
                maxBytes = 5,
            ),
        )
    }

    @Test
    fun `an invalid size is named before a foreign cursor`() {
        assertEquals(
            OutputRefusal.InvalidRange(10L, 10L),
            OutputRange.cursorRequestRefusal(
                stream,
                OutputCursor(otherStream, 10L),
                maxBytes = 0,
            ),
        )
    }

    // --- an explicit range against the extent ----------------------------------

    @Test
    fun `an explicit range inside the extent resolves to itself`() {
        assertEquals(
            RangeResolution.Window(ByteWindow(from = 10L, to = 40L)),
            OutputRange.resolveExplicit(10L, 40L, extent),
        )
    }

    @Test
    fun `an explicit range ending exactly at the committed end resolves`() {
        assertEquals(
            RangeResolution.Window(ByteWindow(from = 90L, to = 100L)),
            OutputRange.resolveExplicit(90L, 100L, extent),
        )
    }

    @Test
    fun `an explicit range one byte past the committed end is refused`() {
        assertEquals(
            RangeResolution.Refused(OutputRefusal.OffsetBeyondCommitted(101L, 100L)),
            OutputRange.resolveExplicit(0L, 101L, extent),
        )
    }

    @Test
    fun `a malformed explicit range is refused before the extent is consulted`() {
        assertEquals(
            RangeResolution.Refused(OutputRefusal.InvalidRange(10L, 10L)),
            OutputRange.resolveExplicit(10L, 10L, extent),
        )
        assertEquals(
            RangeResolution.Refused(OutputRefusal.InvalidRange(-5L, 200L)),
            OutputRange.resolveExplicit(-5L, 200L, extent),
        )
    }

    // --- a cursor against the extent -------------------------------------------

    @Test
    fun `a cursor read inside the extent resolves to the requested window`() {
        assertEquals(
            RangeResolution.Window(ByteWindow(from = 10L, to = 15L)),
            OutputRange.resolveCursor(OutputCursor(stream, 10L), maxBytes = 5, extent),
        )
    }

    @Test
    fun `a cursor read is clamped at the committed end`() {
        assertEquals(
            RangeResolution.Window(ByteWindow(from = 90L, to = 100L)),
            OutputRange.resolveCursor(OutputCursor(stream, 90L), maxBytes = 50, extent),
        )
    }

    @Test
    fun `a cursor exactly at the committed end resolves to the empty window`() {
        assertEquals(
            RangeResolution.Window(ByteWindow(from = 100L, to = 100L)),
            OutputRange.resolveCursor(OutputCursor(stream, 100L), maxBytes = 50, extent),
        )
    }

    @Test
    fun `a cursor past the committed end is refused and not clamped`() {
        assertEquals(
            RangeResolution.Refused(OutputRefusal.OffsetBeyondCommitted(101L, 100L)),
            OutputRange.resolveCursor(OutputCursor(stream, 101L), maxBytes = 50, extent),
        )
    }

    @Test
    fun `a cursor read without a positive size is refused as an invalid range`() {
        assertEquals(
            RangeResolution.Refused(OutputRefusal.InvalidRange(10L, 10L)),
            OutputRange.resolveCursor(OutputCursor(stream, 10L), maxBytes = 0, extent),
        )
    }

    // --- the value types guard their own shape ---------------------------------

    @Test
    fun `a window refuses a negative start and an end before its start`() {
        val negative = assertThrows(IllegalArgumentException::class.java) {
            ByteWindow(from = -1L, to = 5L)
        }
        assertTrue(negative.message?.contains("start") == true, "the message names the field")

        val inverted = assertThrows(IllegalArgumentException::class.java) {
            ByteWindow(from = 5L, to = 4L)
        }
        assertTrue(inverted.message?.contains("end") == true, "the message names the field")
    }

    @Test
    fun `an extent refuses a negative committed end or base`() {
        assertThrows(IllegalArgumentException::class.java) {
            RangeExtent(committedEnd = -1L, currentBase = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RangeExtent(committedEnd = 0L, currentBase = -1L)
        }
    }
}
