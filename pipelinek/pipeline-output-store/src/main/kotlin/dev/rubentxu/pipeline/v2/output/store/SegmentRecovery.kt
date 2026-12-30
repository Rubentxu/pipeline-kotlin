package dev.rubentxu.pipeline.v2.output.store

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * What recovery found in one stream directory, and what it repaired there: the recovered
 * extent, from the layout and its commit record alone.
 *
 * The quantities are kept apart by what they mean, because conflating them is how a reader
 * gets served bytes nobody confirmed. [committedOffset] is the global byte offset the
 * commit record confirms — the only end recovery may publish, before and after the repair.
 * [currentSegmentBase] is where the current segment starts in that same global space, so
 * the committed length inside the current segment is their difference, never either one
 * alone. [currentSegmentBytes] is what physically sits in the current segment file right
 * now, which may run past the committed end (a writer died between write and commit) or
 * fall short of it (the record landed, the payload did not). [releasedBytes] counts the
 * tail dropped past the committed end by this pass, and [unbackedBytes] the bytes the
 * record claims past the payload; a stream is never both, because the decision that
 * produces them ([decideSegmentRecovery]) counts exactly one side of the committed end.
 *
 * [reconciled] says whether this pass owned the stream and repaired it, or only read it
 * because a live writer holds it. The numbers are present either way — a stream being
 * written still has a committed extent worth knowing about — but only a reconciled extent
 * guarantees the uncommitted tail is gone.
 */
internal data class RecoveredExtent(
    /** The last confirmed end: the commit record's global offset, and the only publishable end. */
    val committedOffset: Long,
    /** The global base of the current segment: one past the last sealed segment. */
    val currentSegmentBase: Long,
    /** Bytes physically present in the current segment file when the snapshot was taken. */
    val currentSegmentBytes: Long,
    /** Bytes dropped past [committedOffset] by this pass. Zero unless the stream was reconciled. */
    val releasedBytes: Long,
    /** Bytes [committedOffset] claims past the readable payload. Never repaired by rewinding. */
    val unbackedBytes: Long,
    /** Whether this pass owned the stream and performed the repair, rather than only reading it. */
    val reconciled: Boolean,
) {
    init {
        require(committedOffset >= 0) { "committed offset must be non-negative, got $committedOffset" }
        require(currentSegmentBase >= 0) {
            "current segment base must be non-negative, got $currentSegmentBase"
        }
        require(currentSegmentBytes >= 0) {
            "current segment bytes must be non-negative, got $currentSegmentBytes"
        }
        require(releasedBytes >= 0) { "released bytes must be non-negative, got $releasedBytes" }
        require(unbackedBytes >= 0) { "unbacked bytes must be non-negative, got $unbackedBytes" }
        require(committedOffset >= currentSegmentBase) {
            "committed offset $committedOffset is behind the current segment base $currentSegmentBase"
        }
        require(releasedBytes == 0L || unbackedBytes == 0L) {
            "a stream is never both over-long and unbacked: releasedBytes=$releasedBytes " +
                "unbackedBytes=$unbackedBytes"
        }
        require(reconciled || releasedBytes == 0L) {
            "only a reconciled stream releases bytes, got releasedBytes=$releasedBytes"
        }
    }
}

/**
 * The totals of one recovery pass over every stream directory, before the store reports
 * them. [committedBytes] is the stable part — the same however many times recovery runs —
 * because every extent contributes the commit record's offset whether the pass owned the
 * stream or only read it. The rest is work this pass did: zero on a second call once
 * there is nothing left to repair.
 */
internal data class SegmentRecoveryTotals(
    /** Streams this pass owned and reconciled. A stream held by a live writer is not one. */
    val streamsReconciled: Int,
    /** Streams skipped because a live writer holds them. */
    val streamsOwnedByLiveWriter: Int,
    /** Sum of the confirmed offsets over every stream directory found. */
    val committedBytes: Long,
    /** Uncommitted tail bytes truncated away by this pass. */
    val bytesReleased: Long,
    /** Outstanding reservations this pass deleted after a successful repair. */
    val reservationsReleased: Int,
    /** Bytes commit records claim past the payloads that hold them. Reported, never repaired. */
    val bytesUnbacked: Long,
)

/**
 * The commit record of every stream, and the recovery pass over all of them: reading how
 * far a stream is confirmed, publishing a new confirmed end, and reconciling each
 * directory against its record.
 *
 * ## One authority for the confirmed end
 * The layout ([StreamLayout], owned by [StreamOwnership]) says where a stream's files
 * live; this object says what its commit record means. Reading it and writing it live in
 * exactly one place, so the writer that publishes an end and the reader that trusts one
 * cannot disagree about the format. The record is written to a temporary file and moved
 * into place atomically: a reader sees the previous record or the new one, never a hole
 * in between that an empty file would leave for it to misread as a rewind to zero.
 *
 * ## What stays in the store
 * The store keeps the per-stream locks, the ownership-file exclusion and the truncation
 * primitive, because those are the write authority's mechanisms and other paths (reserve,
 * commit, abandon) hold them too. This object receives them as the narrow ports it needs
 * ([recoverAll]'s parameters) and decides; the store performs. A caller that cannot take
 * the exclusion — a live writer holds the stream — is answered with a read-only extent
 * instead of a repair, so recovery never truncates a writer that is alive right now.
 *
 * ## The repair rule
 * [reconcile] is the only place a crashed writer's uncommitted bytes are dropped: the
 * segment is truncated to the committed length inside it, so the bytes past the last
 * confirmed end disappear and their range becomes reusable instead of a permanent hole.
 * A commit record ahead of its payload is never rewound or extended to match; the
 * shortfall is reported as unbacked, because publishing or rewinding those bytes would
 * fabricate output nobody acknowledged. The arithmetic itself is
 * [decideSegmentRecovery]; this object reads the snapshot it decides over and performs
 * the truncation it names.
 */
internal class SegmentRecovery(
    private val ownership: StreamOwnership,
) {

    /**
     * The global committed offset recorded for [layout]'s stream: the authority on how
     * far the stream is confirmed. Zero when no commit record exists yet, because a stream
     * that never committed has nothing confirmed — absence is zero here and nowhere else:
     * an existing record that cannot be parsed fails loudly instead of reading as zero.
     */
    fun committed(layout: StreamLayout): Long =
        if (Files.exists(layout.commitFile)) {
            parseCommittedOffset(Files.readString(layout.commitFile))
        } else {
            0L
        }

    /**
     * Publish [committedOffset] as the stream's confirmed end, atomically.
     *
     * The record is one number and that number is the authority, so it is written whole to
     * a temporary file in the same directory and moved over the old record. Writing it in
     * place would empty the file first and fill it afterwards, and a reader arriving
     * inside that window would read an empty record — a hole, not an offset.
     */
    fun writeCommit(layout: StreamLayout, committedOffset: Long) {
        val temp = Files.createTempFile(layout.commitFile.parent, "cur-", ".cmt")
        try {
            Files.writeString(temp, commitRecordBody(committedOffset))
            try {
                Files.move(
                    temp,
                    layout.commitFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                // A filesystem that cannot move atomically still moves in one step, which
                // already removes the window: the record is never emptied in place.
                Files.move(temp, layout.commitFile, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** One past the last sealed segment: the global base of the current segment. */
    fun currentBase(layout: StreamLayout): Long = SegmentReader.currentBase(layout.sealedDir)

    /** Bytes physically present in the current segment file, or zero when there is none yet. */
    fun currentSegmentBytes(layout: StreamLayout): Long =
        if (Files.exists(layout.segmentFile)) Files.size(layout.segmentFile) else 0L

    /**
     * The recovered extent of one stream, read without repairing anything: the commit
     * record, the current segment's base and its on-disk size, decided into the confirmed
     * end and the unbacked shortfall. Used for a stream a live writer owns, whose bytes
     * recovery must count but must not touch.
     */
    fun extent(layout: StreamLayout): RecoveredExtent {
        val committedOffset = committed(layout)
        val base = currentBase(layout)
        val onDisk = currentSegmentBytes(layout)
        val decision = decideSegmentRecovery(committedOffset, base, onDisk)
        return RecoveredExtent(
            committedOffset = committedOffset,
            currentSegmentBase = base,
            currentSegmentBytes = onDisk,
            releasedBytes = 0L,
            unbackedBytes = decision.unbackedBytes,
            reconciled = false,
        )
    }

    /**
     * Repair one stream the caller already owns exclusively, and return its extent.
     *
     * The segment is truncated to the committed length inside it when it runs past the
     * confirmed end, so after this call the only bytes a reader can be served are bytes a
     * commit record confirmed. When the record runs past the payload nothing is truncated
     * and the shortfall travels back as [RecoveredExtent.unbackedBytes]. [truncateTo] is
     * the store's truncation primitive, handed in rather than owned here; its failure
     * propagates, and the extent is simply never returned.
     */
    fun reconcile(layout: StreamLayout, truncateTo: (Path, Long) -> Unit): RecoveredExtent {
        val committedOffset = committed(layout)
        val base = currentBase(layout)
        val onDisk = currentSegmentBytes(layout)
        val decision = decideSegmentRecovery(committedOffset, base, onDisk)
        decision.truncateToBytes?.let { truncateTo(layout.segmentFile, it) }
        return RecoveredExtent(
            committedOffset = committedOffset,
            currentSegmentBase = base,
            currentSegmentBytes = onDisk,
            releasedBytes = decision.releasedBytes,
            unbackedBytes = decision.unbackedBytes,
            reconciled = true,
        )
    }

    /**
     * Reconcile every stream directory under the streams root, and total what was found.
     *
     * Each directory is visited under [withExclusiveOwnership] — the store's ownership
     * exclusion, which answers "is a writer alive right now?" with the kernel-held lock:
     * held means alive, and such a stream is counted from a read-only [extent] and left
     * exactly as it is. A stream this pass owns is [reconcile]d and its outstanding
     * reservation deleted, in that order: the reservation goes only after the repair
     * succeeded, so a failed truncation leaves the reservation standing for the next pass
     * rather than releasing a range whose bytes were never reconciled. Every directory
     * contributes its confirmed offset to the totals from the one extent snapshot taken
     * for it, so the committed and unbacked counts describe the same moment.
     *
     * An [IOException] while opening the exclusion is not swallowed by either port: failing
     * to learn who owns a stream is not permission to destroy its bytes, so the pass fails
     * loudly and the caller reconciles again.
     */
    fun recoverAll(
        withExclusiveOwnership: (StreamLayout, () -> Unit) -> Boolean,
        truncateTo: (Path, Long) -> Unit,
    ): SegmentRecoveryTotals {
        val streamRoot = ownership.streamRoot()
        Files.createDirectories(streamRoot)

        var streamsReconciled = 0
        var streamsOwnedByLiveWriter = 0
        var reservationsReleased = 0
        var bytesReleased = 0L
        var committedBytes = 0L
        var bytesUnbacked = 0L

        Files.newDirectoryStream(streamRoot).use { entries ->
            for (entry in entries) {
                if (!Files.isDirectory(entry)) continue
                val layout = ownership.layoutFor(entry)
                var ownedExtent: RecoveredExtent? = null
                val ownedHere = withExclusiveOwnership(layout) {
                    ownedExtent = reconcile(layout, truncateTo)
                    if (Files.deleteIfExists(layout.reservationFile)) reservationsReleased++
                }
                val extent = if (ownedHere) {
                    val reconciledExtent = requireNotNull(ownedExtent) {
                        "the exclusive block ran without producing an extent for ${entry.fileName}"
                    }
                    streamsReconciled++
                    bytesReleased += reconciledExtent.releasedBytes
                    reconciledExtent
                } else {
                    streamsOwnedByLiveWriter++
                    extent(layout)
                }
                committedBytes += extent.committedOffset
                bytesUnbacked += extent.unbackedBytes
            }
        }

        return SegmentRecoveryTotals(
            streamsReconciled = streamsReconciled,
            streamsOwnedByLiveWriter = streamsOwnedByLiveWriter,
            committedBytes = committedBytes,
            bytesReleased = bytesReleased,
            reservationsReleased = reservationsReleased,
            bytesUnbacked = bytesUnbacked,
        )
    }
}

/**
 * Parse the body of a stream's `cur.cmt` as the global committed offset.
 *
 * Two states are recognised, and a third is rejected loudly.
 *
 *   * **Absent** — the file does not exist on disk and a stream that never committed has
 *     no `cur.cmt` at all. Callers translate the absence to `0L` before this function is
 *     reached.
 *   * **Valid** — the body parses as a non-negative `Long`. Whitespace around the digits
 *     is allowed and trimmed off, because the writer is the only party that owns the
 *     format and a stray newline is the kind of integrity the writer can introduce on
 *     its own.
 *   * **Corrupt** — anything else. Substituting `0L` for this case would silently rewind
 *     the stream to its beginning and let a repair truncate the live segment to match a
 *     number nobody confirmed, so the parse surfaces an [IOException] here and lets the
 *     recovery and read paths propagate it as a loud failure: deciding what a corrupt
 *     commit record means is a product decision, and this store does not make it silently.
 *
 * Exposed as `internal` (rather than private) so the test can pin down each branch without
 * touching a disk; the on-disk admission is exercised through the higher paths.
 */
internal fun parseCommittedOffset(content: String): Long {
    val trimmed = content.trim()
    val parsed = trimmed.toLongOrNull()
        ?: throw IOException(
            "cur.cmt body is not a valid long offset: " +
                "<${trimmed.replace("\n", "\\n").replace("\r", "\\r")}>",
        )
    require(parsed >= 0) {
        "cur.cmt body is negative: $parsed"
    }
    return parsed
}

/**
 * The body of a stream's commit record.
 *
 * The writer and the reader are the two ends of ONE format, so the format lives in one
 * place rather than being spelled twice on the way in and once more on the way out. A
 * writer that spelled it differently from its reader would commit records that cannot be
 * read back, and the store would answer "how far is this stream committed" with a refusal
 * — a failure that looks like corruption and is really a typo.
 *
 * The body is never empty. An empty body is what a reader sees when it looks at the file
 * while it is being written in place, and this store refuses to interpret an empty
 * record, because deciding what an unreadable commit record means is a product decision
 * and this store does not make it silently.
 */
internal fun commitRecordBody(committed: Long): String = "$committed\n"
