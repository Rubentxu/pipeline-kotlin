package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputStreamId
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * The reservation lifecycle of one stream: taking a durable reservation, writing frames
 * into it, and publishing them by commit — or releasing the range by abandon.
 *
 * A reservation is durable before the first byte is written: its record lands on disk in
 * [reserve] and only afterwards may [OutputReservation.write] append. Commit publishes the
 * written end through the one commit-record authority ([SegmentRecovery.writeCommit]);
 * abandon truncates the segment back to the bytes that were already committed when the
 * reservation began, so the released range is reusable instead of a permanent hole and the
 * committed cursor does not move.
 *
 * ## What relies on the narrow ports
 * The committed offset and the current segment base are read from [SegmentRecovery], never
 * re-derived here: a second spelling of "how far is this stream confirmed" would drift from
 * the reader that trusts that same record. Segment rotation at reservation time is decided
 * by [decideSegmentRotation]; this class only carries the decision out, and rotation never
 * moves the committed offset. The truncation primitive is handed in ([truncateTo]) because
 * recovery holds the same primitive for its own repair: one shrinking operation, performed
 * by its owner, reached from both paths.
 *
 * ## What stays in the store
 * The per-stream lock the reservation is taken under, the refusal to reserve on a sealed
 * stream, and the claim of the stream directory at open time stay in
 * [SegmentOutputStore], because they are facts about which store is writing, not about the
 * reservation's own lifecycle. [reserve] therefore expects its caller to hold the stream
 * lock; building the reservation — rotation, the durable record, the ownership lock — is
 * this class's whole sequence and is not repeated by callers.
 *
 * Byte offsets, frame ordinals and retained segments stay apart here as everywhere in the
 * store: a reservation speaks only in global byte offsets, and neither the frame index nor
 * the pin consult is ever asked what a commit means.
 */
internal class SegmentCommit(
    private val ownership: StreamOwnership,
    private val recovery: SegmentRecovery,
    private val truncateTo: (Path, Long) -> Unit,
) {

    /**
     * Take a durable reservation of at least [minBytes] on [streamId] and return it.
     *
     * The caller holds the stream lock for the whole call: the committed snapshot, the
     * rotation it may trigger and the reservation record are one moment, and a concurrent
     * writer must not slip between reading the confirmed end and claiming the range past it.
     * The record is durable before this returns, and before any byte is written — the
     * acknowledgement is the reservation itself, not the append.
     */
    fun reserve(
        streamId: OutputStreamId,
        layout: StreamLayout,
        minBytes: Int,
    ): OutputReservation = Reserve(streamId, layout, minBytes)

    /**
     * Seal the current segment and start a new one, so a stream is not one unbounded file.
     * Whether now is the moment is [decideSegmentRotation]; this function only carries the
     * decision out and does nothing when the answer is to keep the segment.
     */
    private fun rotateLocked(layout: StreamLayout, committed: Long, currentBase: Long) {
        val rotation = decideSegmentRotation(committed, currentBase, SEGMENT_MAX_BYTES)
        if (rotation !is SegmentRotation.Rotate) return
        Files.createDirectories(layout.sealedDir)
        Files.move(
            layout.segmentFile,
            layout.sealedDir.resolve(SegmentReader.sealedName(currentBase, rotation.length)),
            StandardCopyOption.REPLACE_EXISTING,
        )
        // The committed offset is GLOBAL and rotation does not move it. Writing `currentBase` here
        // would rewind the stream to the start of the new segment and silently discard every byte
        // already committed — which is what a segmented read-back mismatch looks like from the
        // outside, with no error anywhere.
        recovery.writeCommit(layout, committed)
    }

    private inner class Reserve(
        private val streamId: OutputStreamId,
        private val layout: StreamLayout,
        minBytes: Int,
    ) : OutputReservation {

        override val stream: OutputStreamId get() = streamId
        override val base: Long get() = baseInternal
        override val limit: Long get() = limitInternal
        override val written: Long get() = writtenInternal

        private var writtenInternal = 0L
        private var position = 0L
        private var baseInternal = 0L
        private var limitInternal = 0L
        private var segmentBaseInternal = 0L
        private var open = true

        /** Held for the whole reservation. Closed by [releaseOwnership]. */
        private var ownershipChannel: FileChannel? = null

        init {
            Files.createDirectories(layout.streamDir)
            // Claimed again here, because a reservation can be taken on a handle that was opened
            // before the directory existed. The claim is idempotent: the second call sees the
            // record the first one wrote and does nothing.
            ownership.claim(layout, streamId)
            if (Files.exists(layout.reservationFile)) {
                // A stale reservation must never be honoured — recovery owns that decision. Taking
                // a new one over an unresolved one would strand the first range permanently.
                throw IllegalStateException(
                    "stream ${streamId.value}: an outstanding reservation exists; recover() must " +
                        "resolve it before another is taken (O3)",
                )
            }

            val committed = recovery.committed(layout)
            val currentBase = recovery.currentBase(layout)
            // Rotation is decided by policy inside rotateLocked: it seals the segment only
            // once its committed length has reached the ceiling, and is a no-op below it.
            rotateLocked(layout, committed, currentBase)

            val base = recovery.committed(layout)
            segmentBaseInternal = recovery.currentBase(layout)
            // No truncation happens here, and that is a decision rather than an omission.
            // A segment longer than the committed extent means a writer crashed between write and
            // commit, and SegmentRecovery.reconcile is the single authority that resolves it: it
            // runs on recover(), which is a precondition of any reservation being taken at all —
            // this very initialiser refuses a stream that still carries an outstanding reservation
            // precisely because "recovery owns that decision". Enabling a second truncation here
            // would give that one fact two authorities, and the two would disagree about which is
            // right.

            baseInternal = base
            position = base
            limitInternal = reservationLimit(base, minBytes.toLong(), DEFAULT_RESERVATION_BYTES)

            // The reservation is durable before this returns, and before any byte is written.
            Files.writeString(layout.reservationFile, "$baseInternal|$limitInternal\n")

            // From here until commit/abandon, this stream is OWNED, and any recovery in
            // any process skips it. Taken last, after every failure that could throw, so a reservation
            // that never became durable also never advertises an owner.
            // A reservation that is abandoned without committing or abandoning leaks this channel, and
            // a leaked channel keeps the lock for the life of the process. That failure direction is
            // deliberate: the stream stays unreconcilable, which is the safe way to be wrong. Recovery
            // is still possible after the process dies, because the kernel drops the lock with it.
            val channel = FileChannel.open(
                layout.ownershipFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
            channel.lock()
            ownershipChannel = channel
        }

        override fun write(bytes: ByteArray) {
            ensureOpen()
            if (position + bytes.size > limitInternal) {
                throw OutputReservationExceeded(streamId, position + bytes.size, limitInternal)
            }
            Files.write(
                layout.segmentFile,
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            )
            position += bytes.size
            writtenInternal += bytes.size
        }

        override fun commit(): Long {
            ensureOpen()
            open = false
            // This file is the committed offset, not the size of the segment.
            recovery.writeCommit(layout, position)
            Files.deleteIfExists(layout.reservationFile)
            // Released AFTER the commit record lands: releasing first would open a window in which a
            // recovery sees neither an owner nor the bytes, and reconciles a range that is about to be
            // committed rather than one that was abandoned.
            releaseOwnership()
            return position
        }

        override fun abandon(): Long {
            ensureOpen()
            open = false
            // Truncate back to what was committed in this segment, so the range is reusable rather
            // than a permanent hole. This is the release that makes the order dense, and it does not
            // publish anything: the commit record still names the old end.
            truncateTo(layout.segmentFile, segmentBytesKeptOnAbandon(baseInternal, segmentBaseInternal))
            Files.deleteIfExists(layout.reservationFile)
            releaseOwnership()
            return baseInternal
        }

        private fun ensureOpen() {
            check(open) { "reservation on ${streamId.value} is already closed" }
        }

        /** Idempotent: a second call is a no-op rather than an error, so `finally` blocks can be free. */
        private fun releaseOwnership() {
            val channel = ownershipChannel ?: return
            ownershipChannel = null
            channel.close()
        }
    }

    private companion object {
        const val DEFAULT_RESERVATION_BYTES = 64L * 1024L
        const val SEGMENT_MAX_BYTES = 8L * 1024L * 1024L
    }
}
