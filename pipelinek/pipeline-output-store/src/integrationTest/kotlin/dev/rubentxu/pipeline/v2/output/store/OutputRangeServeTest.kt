package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputCursor
import dev.rubentxu.pipeline.v2.output.OutputDigest
import dev.rubentxu.pipeline.v2.output.OutputReadDigestedResult
import dev.rubentxu.pipeline.v2.output.OutputReadResult
import dev.rubentxu.pipeline.v2.output.OutputRefusal
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Serving a resolved window across segment boundaries, through the published read ports and
 * through [OutputRange] itself.
 *
 * The segment set is fabricated on disk — two sealed segments and the current segment, under
 * the names the reader parses — because the case under trial is the walk across them, not the
 * rotation that produced them. The bytes at every offset are distinct, so a byte served twice
 * or skipped at a boundary changes the answer and is visible here.
 *
 * ## Why this is an integration test
 * The resolution of a window against an extent is pure and covered by `OutputRangeTest`. What
 * it cannot cover is the assembly: sealed segment, sealed segment, then current segment,
 * copied into one page with no byte repeated at the joins.
 */
class OutputRangeServeTest {

    @TempDir
    lateinit var root: Path

    private val stream = OutputStreamId("run/op/stdout")

    private lateinit var ownership: StreamOwnership
    private lateinit var store: SegmentOutputStore

    /** The whole stream: ten bytes per segment, every byte distinct. */
    private val payload = "0123456789ABCDEFGHIJabcdefghij".toByteArray()

    @BeforeEach
    fun buildStore() {
        ownership = StreamOwnership(root, StreamLocks())
        store = SegmentOutputStore(
            root = root,
            pinConsult = object : DirectoryPinConsult {
                override fun pinsOfDirectory(directoryName: String): DirectoryPinAnswer =
                    DirectoryPinAnswer.Answered(emptyList())
            },
        )
    }

    /**
     * Lay down the segment set: `[0,10)` and `[10,20)` sealed, `[20,30)` current, and a commit
     * record confirming all thirty bytes. With [firstSealed] absent the first ten bytes are a
     * retention gap the reader must refuse rather than bridge.
     */
    private fun fabricate(firstSealed: Boolean = true): StreamLayout {
        val layout = ownership.layout(stream)
        Files.createDirectories(layout.streamDir)
        Files.createDirectories(layout.sealedDir)
        if (firstSealed) {
            Files.write(
                layout.sealedDir.resolve(SegmentReader.sealedName(0L, 10L)),
                payload.copyOfRange(0, 10),
            )
        }
        Files.write(
            layout.sealedDir.resolve(SegmentReader.sealedName(10L, 10L)),
            payload.copyOfRange(10, 20),
        )
        Files.write(layout.segmentFile, payload.copyOfRange(20, 30))
        Files.writeString(layout.commitFile, "30\n")
        store.recover()
        return layout
    }

    @Test
    fun `a range crossing two segments serves each byte exactly once`() {
        fabricate()

        val page = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.readRange(stream, 5L, 25L),
        )

        assertArrayEquals(payload.copyOfRange(5, 25), page.page.bytes)
        assertEquals(5L, page.page.from)
        assertEquals(30L, page.page.committedEnd)
        assertEquals(OutputCursor(stream, 25L), page.page.next)
    }

    @Test
    fun `a range starting exactly at a segment boundary does not repeat the byte before it`() {
        fabricate()

        val fromSealed = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.readRange(stream, 10L, 20L),
        )
        val fromCurrent = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.readRange(stream, 20L, 30L),
        )

        assertArrayEquals(payload.copyOfRange(10, 20), fromSealed.page.bytes)
        assertArrayEquals(payload.copyOfRange(20, 30), fromCurrent.page.bytes)
    }

    @Test
    fun `a range ending exactly at a segment boundary serves nothing past it`() {
        fabricate()

        val first = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.readRange(stream, 0L, 10L),
        )
        val both = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.readRange(stream, 0L, 20L),
        )

        assertArrayEquals(payload.copyOfRange(0, 10), first.page.bytes)
        assertArrayEquals(payload.copyOfRange(0, 20), both.page.bytes)
    }

    @Test
    fun `a digested range crossing segments digests the bytes it served`() {
        fabricate()

        val digested = assertInstanceOf(
            OutputReadDigestedResult.Digested::class.java,
            store.readRangeDigested(stream, 5L, 25L),
        )

        assertArrayEquals(payload.copyOfRange(5, 25), digested.page.bytes)
        assertEquals(
            OutputDigest.sha256Of(payload.copyOfRange(5, 25)).hex,
            digested.digest.hex,
        )
    }

    @Test
    fun `a cursor read crossing segments resumes after the last byte served`() {
        fabricate()

        val page = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.read(stream, OutputCursor(stream, 8L), maxBytes = 14),
        )

        assertArrayEquals(payload.copyOfRange(8, 22), page.page.bytes)
        assertEquals(OutputCursor(stream, 22L), page.page.next)
    }

    @Test
    fun `OutputRange serves a resolved window across segments on its own`() {
        val layout = fabricate()
        val extent = RangeExtent(committedEnd = 30L, currentBase = 20L)
        val resolution = OutputRange.resolveExplicit(8L, 22L, extent)
        val window = assertInstanceOf(RangeResolution.Window::class.java, resolution).window

        val page = assertInstanceOf(
            OutputReadResult.Page::class.java,
            OutputRange.serve(stream, layout, window, extent),
        )

        assertArrayEquals(payload.copyOfRange(8, 22), page.page.bytes)
    }

    @Test
    fun `a range whose first segment is gone is a retention gap, not substituted bytes`() {
        fabricate(firstSealed = false)

        val refused = assertInstanceOf(
            OutputReadResult.Refused::class.java,
            store.readRange(stream, 0L, 15L),
        )

        assertEquals(
            OutputRefusal.RetentionGap(
                stream = stream,
                requestedRange = 0L until 15L,
                lastCommitted = 0L,
            ),
            refused.reason,
        )
    }

    @Test
    fun `the published refusals still answer at the boundaries`() {
        fabricate()

        assertEquals(
            OutputRefusal.OffsetBeyondCommitted(31L, 30L),
            assertInstanceOf(OutputReadResult.Refused::class.java, store.readRange(stream, 0L, 31L)).reason,
        )
        assertEquals(
            OutputRefusal.InvalidRange(5L, 5L),
            assertInstanceOf(OutputReadResult.Refused::class.java, store.readRange(stream, 5L, 5L)).reason,
        )
        assertEquals(
            OutputRefusal.OffsetBeyondCommitted(31L, 30L),
            assertInstanceOf(
                OutputReadResult.Refused::class.java,
                store.read(stream, OutputCursor(stream, 31L), maxBytes = 5),
            ).reason,
        )

        val atEnd = assertInstanceOf(
            OutputReadResult.Page::class.java,
            store.read(stream, OutputCursor(stream, 30L), maxBytes = 5),
        )
        assertEquals(0, atEnd.page.bytes.size, "a cursor at the committed end serves an empty page")
        assertEquals(null, atEnd.page.next)
    }
}
