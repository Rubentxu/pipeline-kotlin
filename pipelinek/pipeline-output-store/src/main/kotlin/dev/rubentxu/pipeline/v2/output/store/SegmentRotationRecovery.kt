package dev.rubentxu.pipeline.v2.output.store

/**
 * When the current segment rotates, and what recovery repairs — the decisions, separated from
 * the I/O that carries them out, so they can be exercised without a filesystem.
 *
 * ## The decision and nothing else
 *
 * [SegmentOutputStore] remains the executor: it reads the committed offset, the current
 * segment's base and its on-disk size, asks here, and then moves or truncates files. What it no
 * longer does is compute the answer inline, in three places that spelled the same arithmetic
 * differently: the rotation threshold at reservation time, the truncation target during
 * reconciliation, and the unbacked count during recovery. One arithmetic, one owner, so the
 * three answers cannot drift apart and each can be measured on its own.
 *
 * The quantities are plain offsets and lengths at this boundary, but the ANSWERS are typed by
 * what they mean: a [SegmentRotation.Rotate] carries a segment LENGTH (never a global offset),
 * and a [SegmentRecoveryDecision] distinguishes the size a segment file is truncated TO from
 * the bytes released and the bytes a commit record claims but the segment does not hold.
 * Passing one where the other belongs is the error this boundary exists to make visible.
 */

/** Whether the current segment is sealed and a new one opened, and how long the sealed one is. */
internal sealed interface SegmentRotation {

    /** The current segment stays open: its committed length is below the ceiling. */
    data object KeepCurrentSegment : SegmentRotation

    /**
     * Seal the current segment. [length] is its committed length in bytes — the whole segment,
     * including any overshoot past the ceiling, because a reservation commits what it commits
     * and rotation never discards or splits committed bytes.
     */
    data class Rotate(val length: Long) : SegmentRotation {
        init {
            require(length > 0) { "a rotated segment must hold at least one byte, got $length" }
        }
    }
}

/**
 * Decide whether the segment holding `[currentBase, committed)` rotates.
 *
 * Rotation happens exactly when the committed length in the current segment reaches
 * [segmentMaxBytes]: at the ceiling it rotates, one byte below it does not. The decision is
 * monotone in the length — once a length rotates, every longer length does too — and a
 * committed offset at or behind [currentBase] (an empty segment, or a state where the commit
 * record has not caught up with the sealed segments) never rotates anything.
 *
 * The committed offset itself is not part of the answer: rotation seals bytes under the base
 * they already occupy and the global committed offset does not move, so sealing can never
 * rewind or extend what a reader was promised.
 */
internal fun decideSegmentRotation(
    committed: Long,
    currentBase: Long,
    segmentMaxBytes: Long,
): SegmentRotation {
    require(committed >= 0) { "committed offset must be non-negative, got $committed" }
    require(currentBase >= 0) { "current segment base must be non-negative, got $currentBase" }
    require(segmentMaxBytes > 0) { "segment ceiling must be positive, got $segmentMaxBytes" }
    val length = committed - currentBase
    return if (length >= segmentMaxBytes) {
        SegmentRotation.Rotate(length)
    } else {
        SegmentRotation.KeepCurrentSegment
    }
}

/**
 * What reconciliation does to one stream's current segment, decided from a single snapshot:
 * the global committed offset, the current segment's base and the bytes physically in it.
 *
 * Exactly one of three shapes holds:
 * - the segment runs PAST the committed end (a writer died between write and commit): truncate
 *   it to [truncateToBytes] and count the excess as [releasedBytes];
 * - the segment ends exactly at the committed end: nothing to do;
 * - the commit record runs past the segment (the record landed, the payload did not): report
 *   [unbackedBytes] and repair nothing — publishing or rewinding those bytes would fabricate
 *   output nobody acknowledged, so the deficit stays visible to the reads that need it.
 */
internal data class SegmentRecoveryDecision(
    /** The size the segment file is truncated to, or `null` when it is left as it is. */
    val truncateToBytes: Long?,
    /** Bytes dropped from past the committed end. Zero unless a truncation happens. */
    val releasedBytes: Long,
    /** Bytes the commit record claims past the readable end. Zero unless the payload is short. */
    val unbackedBytes: Long,
) {
    init {
        require(releasedBytes >= 0) { "released bytes must be non-negative, got $releasedBytes" }
        require(unbackedBytes >= 0) { "unbacked bytes must be non-negative, got $unbackedBytes" }
        require(truncateToBytes == null || truncateToBytes >= 0) {
            "truncate target must be non-negative, got $truncateToBytes"
        }
        require((truncateToBytes == null) == (releasedBytes == 0L)) {
            "a truncation happens exactly when bytes are released: truncateToBytes=$truncateToBytes releasedBytes=$releasedBytes"
        }
        require(releasedBytes == 0L || unbackedBytes == 0L) {
            "a segment is never both over-long and unbacked: releasedBytes=$releasedBytes unbackedBytes=$unbackedBytes"
        }
    }
}

/**
 * Decide the repair for one stream from `[currentBase, committed)` and [onDiskBytes].
 *
 * The readable end is `currentBase + onDiskBytes`. Past the committed end, the keep-size is
 * exactly the committed length inside the segment, so after the truncation the readable end
 * IS the committed offset: the committed prefix survives whole, the unacknowledged tail is
 * gone, and the range the tail occupied is reusable instead of a permanent hole. Short of the
 * committed end, nothing is truncated and the shortfall is reported as unbacked.
 *
 * `committed >= currentBase` is the stream invariant (rotation seals committed bytes and
 * never moves the committed offset below the new base), so a snapshot that breaks it is
 * refused loudly rather than repaired silently.
 */
internal fun decideSegmentRecovery(
    committed: Long,
    currentBase: Long,
    onDiskBytes: Long,
): SegmentRecoveryDecision {
    require(committed >= 0) { "committed offset must be non-negative, got $committed" }
    require(currentBase >= 0) { "current segment base must be non-negative, got $currentBase" }
    require(onDiskBytes >= 0) { "on-disk segment bytes must be non-negative, got $onDiskBytes" }
    require(committed >= currentBase) {
        "committed offset $committed is behind the current segment base $currentBase"
    }
    val excess = currentBase + onDiskBytes - committed
    return if (excess > 0) {
        SegmentRecoveryDecision(
            truncateToBytes = onDiskBytes - excess,
            releasedBytes = excess,
            unbackedBytes = 0L,
        )
    } else {
        SegmentRecoveryDecision(
            truncateToBytes = null,
            releasedBytes = 0L,
            unbackedBytes = -excess,
        )
    }
}

/**
 * The exclusive end of a reservation taken at [committedBase]: past the larger of the caller's
 * minimum and the store's default. The range `[committedBase, limit)` is the internal range
 * every write is checked against, so its bound is owned here rather than spelled inline.
 */
internal fun reservationLimit(committedBase: Long, minimumBytes: Long, defaultBytes: Long): Long {
    require(committedBase >= 0) { "reservation base must be non-negative, got $committedBase" }
    require(minimumBytes >= 0) { "minimum reservation must be non-negative, got $minimumBytes" }
    require(defaultBytes > 0) { "default reservation must be positive, got $defaultBytes" }
    return committedBase + maxOf(minimumBytes, defaultBytes)
}

/**
 * How many bytes of the current segment survive an abandoned reservation: exactly the bytes
 * that were already committed inside it when the reservation began, so the segment returns to
 * its committed length and the abandoned range becomes reusable. Never negative — a segment
 * base past the committed base (the reservation began right after a rotation) keeps nothing.
 */
internal fun segmentBytesKeptOnAbandon(committedBase: Long, segmentBase: Long): Long {
    require(committedBase >= 0) { "committed base must be non-negative, got $committedBase" }
    require(segmentBase >= 0) { "segment base must be non-negative, got $segmentBase" }
    return (committedBase - segmentBase).coerceAtLeast(0L)
}
