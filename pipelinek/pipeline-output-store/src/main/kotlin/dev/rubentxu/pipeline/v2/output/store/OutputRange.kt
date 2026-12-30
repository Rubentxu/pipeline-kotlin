package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputCursor
import dev.rubentxu.pipeline.v2.output.OutputReadDigestedResult
import dev.rubentxu.pipeline.v2.output.OutputReadResult
import dev.rubentxu.pipeline.v2.output.OutputRefusal
import dev.rubentxu.pipeline.v2.output.OutputStreamId

/**
 * A half-open range of committed bytes, `[from, to)`, in global stream offsets.
 *
 * The offsets are byte offsets and nothing else: not frame ordinals, which belong to the frame
 * index, and not retained-segment addresses, which belong to the pin consult. Keeping the three
 * apart is what lets a window be resolved against an extent without consulting either of the
 * other two authorities.
 *
 * An empty window is representable because a cursor read positioned exactly at the committed
 * end asks for `[extent, extent)` and is answered with an empty page, not a refusal. A window
 * whose end precedes its start, or that begins before the stream, is not a window at all and
 * is refused at construction rather than resolved later.
 */
internal data class ByteWindow(
    val from: Long,
    val to: Long,
) {
    init {
        require(from >= 0L) { "window start must be non-negative, got $from" }
        require(to >= from) { "window end $to precedes its start $from" }
    }
}

/**
 * The extent snapshot a read is resolved against: how far the stream is committed, and where
 * the current segment begins in the same global offset space.
 *
 * The store reads both numbers under the stream lock and hands them down, so this component
 * never forms a second opinion about how far a stream is committed. [currentBase] may exceed
 * [committedEnd] only where the on-disk state is already corrupt; that shape is passed through
 * untouched so the segment walk downstream can refuse it as a retention gap, exactly as it did
 * when the numbers travelled as bare parameters.
 */
internal data class RangeExtent(
    val committedEnd: Long,
    val currentBase: Long,
) {
    init {
        require(committedEnd >= 0L) { "committed end must be non-negative, got $committedEnd" }
        require(currentBase >= 0L) { "current segment base must be non-negative, got $currentBase" }
    }
}

/**
 * What a requested range resolved to against an extent: a servable [ByteWindow], or the
 * refusal that says why the request names bytes this stream cannot serve right now.
 */
internal sealed interface RangeResolution {

    /** The request is servable: read exactly this window. */
    data class Window(val window: ByteWindow) : RangeResolution

    /** The request is refused, with the reason named as data. */
    data class Refused(val reason: OutputRefusal) : RangeResolution
}

/**
 * Translating a requested byte range against the committed extent into the window that can be
 * served, and serving it: the `ByteWindow+Extent→Frames` seam of the segment store.
 *
 * ## What lives here
 * Everything that decides *which bytes* a read names: the request checks that need no extent
 * ([cursorRequestRefusal], [explicitRequestRefusal]), the resolution of a request against an
 * extent snapshot ([resolveCursor], [resolveExplicit]) and the hand-off to the segment walk
 * that assembles the page ([serve], [serveDigested]).
 *
 * ## What deliberately stays in the store
 * The authority question (whether this store may serve reads at all), the directory's absence
 * ([OutputRefusal.UnknownStream]) and its recorded owner, and the per-stream lock that pins
 * the segment set for the whole read. Those are edge facts about *which store* is asking; the
 * window translation here is a fact about *which bytes* were asked for. Absence therefore
 * stays separate from refusal: a stream nobody opened is answered by the store before this
 * component is consulted, and a range past the committed end is answered here without ever
 * learning whether the directory exists.
 *
 * Serving must happen under the stream lock, held by the caller until the page is assembled:
 * the extent snapshot and the segment files it describes have to be the same moment, or a
 * rotation between the snapshot and the walk would serve a window neither number describes.
 * The frame index and the pin consult are never consulted here — byte offsets, frame ordinals
 * and retained segments are three different orders, and conflating any two of them is how a
 * reader ends up serving bytes from a segment nobody retained for it.
 */
internal object OutputRange {

    /**
     * The refusal for a cursor request that is malformed on its face, or `null` when it names
     * a position in the addressed stream with a positive size.
     *
     * Checked in this order, as they were when the store spelled them inline: a non-positive
     * size is an invalid range first, and only then is a cursor naming another stream a
     * foreign stream. A cursor from another stream is refused rather than clamped, because
     * clamping would hand back the other stream's bytes at the same offset — a silent wrong
     * answer rather than an error.
     */
    fun cursorRequestRefusal(
        stream: OutputStreamId,
        cursor: OutputCursor,
        maxBytes: Int,
    ): OutputRefusal? = when {
        maxBytes <= 0 ->
            OutputRefusal.InvalidRange(cursor.committedOffset, cursor.committedOffset)
        cursor.stream != stream ->
            OutputRefusal.ForeignStream(expected = stream, actual = cursor.stream)
        else -> null
    }

    /**
     * The refusal for an explicit range that is malformed on its face, or `null` when it is a
     * non-empty half-open range starting at or after zero.
     */
    fun explicitRequestRefusal(from: Long, to: Long): OutputRefusal? =
        if (from < 0L || to <= from) OutputRefusal.InvalidRange(from, to) else null

    /**
     * Resolve a cursor read against [extent]: the window from the cursor's offset, at most
     * [maxBytes] long, clamped at the committed end.
     *
     * A cursor past the committed end is refused rather than clamped to an empty page at the
     * end, because that cursor most often names bytes a recovery released as uncommitted, and
     * silently re-anchoring it would serve the wrong position as if it were the right one. A
     * cursor exactly at the end resolves to the empty window and is served as an empty page.
     * The request checks are restated here so this function is total on its own terms; the
     * store runs [cursorRequestRefusal] at the edge first, in its original order.
     */
    fun resolveCursor(
        cursor: OutputCursor,
        maxBytes: Int,
        extent: RangeExtent,
    ): RangeResolution {
        if (maxBytes <= 0) {
            return RangeResolution.Refused(
                OutputRefusal.InvalidRange(cursor.committedOffset, cursor.committedOffset),
            )
        }
        if (cursor.committedOffset > extent.committedEnd) {
            return RangeResolution.Refused(
                OutputRefusal.OffsetBeyondCommitted(cursor.committedOffset, extent.committedEnd),
            )
        }
        val end = minOf(cursor.committedOffset + maxBytes, extent.committedEnd)
        return RangeResolution.Window(ByteWindow(from = cursor.committedOffset, to = end))
    }

    /**
     * Resolve an explicit range against [extent]: the range itself when it is servable, or the
     * refusal that names why it is not — malformed first, then past the committed end. Unlike a
     * cursor read there is no clamping: the caller named both ends, so serving a shorter range
     * than the one named would answer a question nobody asked.
     */
    fun resolveExplicit(from: Long, to: Long, extent: RangeExtent): RangeResolution {
        explicitRequestRefusal(from, to)?.let { return RangeResolution.Refused(it) }
        if (to > extent.committedEnd) {
            return RangeResolution.Refused(
                OutputRefusal.OffsetBeyondCommitted(to, extent.committedEnd),
            )
        }
        return RangeResolution.Window(ByteWindow(from = from, to = to))
    }

    /**
     * Serve [window] out of [layout]'s segment set, assembling its bytes across however many
     * sealed segments and the current segment the window crosses. Each byte is copied exactly
     * once, from the segment that holds its offset.
     */
    fun serve(
        stream: OutputStreamId,
        layout: StreamLayout,
        window: ByteWindow,
        extent: RangeExtent,
    ): OutputReadResult = SegmentReader.readRange(
        stream = stream,
        sealedDir = layout.sealedDir,
        segmentFile = layout.segmentFile,
        committedEnd = extent.committedEnd,
        currentBase = extent.currentBase,
        from = window.from,
        to = window.to,
    )

    /**
     * Serve [window] and digest it in the same pass over the segment set. The refusal cases are
     * the same facts [serve] refuses on, carried in the digested result shape.
     */
    fun serveDigested(
        stream: OutputStreamId,
        layout: StreamLayout,
        window: ByteWindow,
        extent: RangeExtent,
    ): OutputReadDigestedResult = SegmentReader.readRangeDigested(
        stream = stream,
        sealedDir = layout.sealedDir,
        segmentFile = layout.segmentFile,
        committedEnd = extent.committedEnd,
        currentBase = extent.currentBase,
        from = window.from,
        to = window.to,
    )
}
