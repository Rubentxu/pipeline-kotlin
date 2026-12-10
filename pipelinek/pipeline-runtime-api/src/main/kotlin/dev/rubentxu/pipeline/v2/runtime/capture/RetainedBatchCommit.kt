package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * One capture staged outside the commitment, ready to publish.
 *
 * The bytes are already secured: the digest address holds them — or shares them with
 * an identical capture — and [stagedVisible] holds a verified copy waiting for its
 * visible name. Nothing here is published yet: no record names [captureId] and no
 * visible copy carries the bytes, so withdrawing a staged capture removes only
 * staging and unadopted addresses, never a confirmed capture.
 */
data class PreparedCapture(
    val captureId: String,
    val runId: String,
    val stageName: String,
    val name: String,
    val sha256: String,
    val size: Long,
    /** Verified copy of the bytes, published at [visibleTarget] only by the commitment. */
    val stagedVisible: Path,
    /** Where the visible copy becomes readable once the commitment publishes it. */
    val visibleTarget: Path,
    /** Digest address this attempt occupied, or null when it shared one already held. */
    val occupiedBlob: Path?,
)

/**
 * What the commitment of one batch decided.
 *
 * The commitment is the only writer of records and the only mover of staged bytes
 * into visible names, and one namespace commits at a time. Preparation — bounded
 * copies, digests, blob placement — happens outside it. The two stores the batch
 * touches, the retention tree and the event lane, commit independently: a committed
 * batch whose event never follows is readable by identity but was never announced,
 * and a withdrawn batch announces only its failure. A reader that resolves an
 * identity without a following publication event treats it as unannounced, never as
 * published.
 */
sealed interface BatchResult {
    /**
     * Every entry is published: each record is written, each visible copy carries
     * the committed bytes, and every id in [captureIds] resolves through the store.
     */
    data class Committed(val captureIds: List<String>) : BatchResult

    /**
     * Nothing of the batch stays published: the records the commitment wrote are
     * removed, previous visibles are restored, staged copies are taken back, and
     * [cause] — the failure that stopped the batch, first and untouched — carries
     * the cleanup failures after it. [residue] holds the paths the take-back could
     * not remove; [conserved] holds the digest addresses kept because no readable
     * index proved them unowned. Confirmed captures of other batches are never
     * among either list.
     */
    data class Withdrawn(
        val cause: Throwable,
        val residue: List<Path>,
        val conserved: List<Path>,
    ) : BatchResult

    /**
     * Every entry is published, and a later cleanup is still pending.
     *
     * The commitment already wrote each record and moved each staged copy into
     * its visible name: every id in [captureIds] resolves through the store, so
     * the announced set is the committed set. What failed is strictly after the
     * commitment — removing the stashed previous visibles — so the verdict stays
     * a success and the leftovers are declared instead of converting the batch
     * into a failure: [residue] holds the backup paths still on disk, and
     * [cleanupCause] — the first removal failure, with the rest suppressed after
     * it — says why they stayed. Removing them reconciles the store; the captures
     * stay valid either way.
     */
    data class CommittedWithPendingCleanup(
        val captureIds: List<String>,
        val residue: List<Path>,
        val cleanupCause: Throwable,
    ) : BatchResult
}

/**
 * The refusal of a commitment the retention store cannot honour.
 *
 * It remains an [IllegalStateException] on purpose: the archive boundary catches
 * every exception and re-emits the refusal as a typed failure, so naming the
 * failure changes what a reader of the throw site sees without changing what the
 * caller handles. It stays internal because no caller outside this module maps
 * it: the boundary answers every commitment failure the same way, with the cause
 * first and the residue after it.
 */
internal class BatchCommitRefusal(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * What taking back a batch that never committed left behind.
 *
 * [residue] holds the paths the take-back could not remove; [conserved] holds the
 * digest addresses kept because no readable index proved them unowned. Neither list
 * ever names a confirmed capture of another batch.
 */
data class BatchTakeBack(
    val residue: List<Path>,
    val conserved: List<Path>,
)

/**
 * Commits one prepared batch as a unit of consistency.
 *
 * Preparation stays outside the commitment: the copies are bounded, the digests
 * are measured and the blobs are placed before this call. What this call serializes,
 * per namespace — the digest zone of one run and stage — is only the commitment
 * itself: re-validating each address, writing each record, and moving each staged
 * copy into its visible name. The previous visible stays readable until its entry
 * commits: identical bytes keep the stored file closed, changed bytes move the
 * previous copy aside first and restore it when the batch withdraws.
 *
 * A batch that fails withdraws instead of publishing partially: the records this
 * call wrote are removed, previous visibles are restored, staged copies are taken
 * back, and occupied addresses go back only when the index — read under the same
 * commitment — proves no record adopted them. An address the index cannot answer
 * for is conserved and named in [BatchResult.Withdrawn.conserved], never taken
 * back on suspicion.
 *
 * The quota the preparation charged is logical: it caps the retained bytes the
 * receipts name. The transient occupancy is real and larger — staging, staged
 * visible, visible and blob copies of one file coexist — and it is not what the
 * quota governs.
 *
 * The exclusion is one lock per namespace inside this process: two commitments of
 * one zone never interleave, but the lock is invisible to other processes and to
 * every reader. A reader resolves records without taking it, so it may observe an
 * intermediate record of a commitment still in flight; a record only becomes an
 * announced capture through the publication event the caller emits afterwards.
 * Committing from two processes over one control root is outside the supported
 * scope: the control root is a local trusted directory owned by one runner.
 */
fun RetainedCaptureStore.commitBatch(blobDir: Path, staged: List<PreparedCapture>): BatchResult {
    val guard = batchLockFor(blobDir)
    guard.lock()
    try {
        return commitLocked(this, blobDir, staged)
    } finally {
        guard.unlock()
    }
}

/**
 * Takes back a batch that never reached the commitment — a preparation that failed
 * before any record named it.
 *
 * No record exists for these entries and no visible was touched, so the take-back
 * removes only staging and unadopted addresses, under the same commitment that
 * decides adoption. Cleanup failures attach to [cause] after it instead of
 * replacing it; the returned take-back names what could not be removed and what
 * was conserved on uncertainty.
 */
fun RetainedCaptureStore.abandonBatch(
    blobDir: Path,
    staged: List<PreparedCapture>,
    cause: Throwable,
): BatchTakeBack {
    val guard = batchLockFor(blobDir)
    guard.lock()
    try {
        val takeBack = TakeBackCollector()
        for (entry in staged) {
            storeRemoveQuietly(this, entry.stagedVisible, takeBack, cause)
        }
        sweepBlobs(this, blobDir, staged.mapNotNull { it.occupiedBlob }, takeBack, cause)
        return BatchTakeBack(takeBack.residue.toList(), takeBack.conserved.toList())
    } finally {
        guard.unlock()
    }
}

private fun commitLocked(
    store: RetainedCaptureStore,
    blobDir: Path,
    staged: List<PreparedCapture>,
): BatchResult {
    if (staged.isEmpty()) return BatchResult.Committed(emptyList())
    val retentionRoot: Path
    val recordDir: Path
    try {
        retentionRoot = store.retentionRootFor(blobDir)
        recordDir = store.recordDirFor(blobDir)
    } catch (e: Exception) {
        // The commitment never started — no record names this batch — so the
        // staged entries are taken back the same way a failed preparation is:
        // staging removed, unadopted addresses released, leftovers named after
        // the cause that stopped the batch.
        val takeBack = store.abandonBatch(blobDir, staged, e)
        return BatchResult.Withdrawn(e, takeBack.residue, takeBack.conserved)
    }
    val attempt = CommitAttempt()
    try {
        for (entry in staged) {
            revalidateBlob(entry, blobDir)
            val body = store.recordBody(entry.runId, entry.stageName, entry.name, entry.sha256, entry.size)
            store.writeRecordFile(recordDir, entry.captureId, body)
            attempt.recordsWritten.add(recordDir.resolve(entry.captureId))
            publishStaged(store, entry, retentionRoot, attempt)
        }
    } catch (failure: Exception) {
        val takeBack = rollbackLocked(store, blobDir, staged, attempt, failure)
        return BatchResult.Withdrawn(failure, takeBack.residue.toList(), takeBack.conserved.toList())
    }
    val pending = sweepBackupsQuietly(store, attempt)
    if (pending != null) {
        return BatchResult.CommittedWithPendingCleanup(
            captureIds = staged.map { it.captureId },
            residue = pending.residue,
            cleanupCause = pending.cause,
        )
    }
    return BatchResult.Committed(staged.map { it.captureId })
}

private fun rollbackLocked(
    store: RetainedCaptureStore,
    blobDir: Path,
    staged: List<PreparedCapture>,
    attempt: CommitAttempt,
    cause: Throwable,
): TakeBackCollector {
    val takeBack = TakeBackCollector()
    for (record in attempt.recordsWritten) {
        storeRemoveQuietly(store, record, takeBack, cause)
    }
    for (mark in attempt.published) {
        restoreVisible(store, mark, takeBack, cause)
    }
    for (entry in staged) {
        storeRemoveQuietly(store, entry.stagedVisible, takeBack, cause)
    }
    sweepBlobs(store, blobDir, staged.mapNotNull { it.occupiedBlob }, takeBack, cause)
    return takeBack
}

private fun restoreVisible(
    store: RetainedCaptureStore,
    mark: PublishedMark,
    takeBack: TakeBackCollector,
    cause: Throwable,
) {
    val backup = mark.backup
    if (backup != null) {
        try {
            Files.move(backup, mark.entry.visibleTarget, StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: Exception) {
            cause.addSuppressed(failure)
            takeBack.residue.add(mark.entry.visibleTarget)
            takeBack.residue.add(backup)
        }
        return
    }
    if (mark.targetPublished && stillOurs(mark.entry)) {
        storeRemoveQuietly(store, mark.entry.visibleTarget, takeBack, cause)
    }
}

private fun stillOurs(entry: PreparedCapture): Boolean = try {
    Files.isRegularFile(entry.visibleTarget, LinkOption.NOFOLLOW_LINKS) &&
        Files.size(entry.visibleTarget) == entry.size &&
        Sha256.ofFile(entry.visibleTarget) == entry.sha256
} catch (_: Exception) {
    false
}

private fun publishStaged(
    store: RetainedCaptureStore,
    entry: PreparedCapture,
    retentionRoot: Path,
    attempt: CommitAttempt,
) {
    val target = entry.visibleTarget
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        if (!readAttributesNoFollow(target).isRegularFile) {
            throw BatchCommitRefusal(
                "visible name '${entry.name}' is not a regular stored file: refusing to write through it",
            )
        }
        if (Files.size(target) == entry.size && Sha256.ofFile(target) == entry.sha256) {
            store.removePath(entry.stagedVisible)
            attempt.published.add(PublishedMark(entry, backup = null, targetPublished = false))
            return
        }
    }
    Files.createDirectories(target.parent)
    requireInsideRetention(target.parent, retentionRoot, "visible name '${entry.name}'")
    val backup = if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        val shelter = target.parent.resolve(".backup-${UUID.randomUUID()}")
        Files.move(target, shelter)
        shelter
    } else {
        null
    }
    val mark = PublishedMark(entry, backup = backup, targetPublished = false)
    attempt.published.add(mark)
    Files.move(entry.stagedVisible, target)
    requireInsideRetention(target.parent, retentionRoot, "visible name '${entry.name}'")
    if (!readAttributesNoFollow(target).isRegularFile) {
        throw BatchCommitRefusal("stored visible '${entry.name}' is not a regular file")
    }
    val size = Files.size(target)
    val sha = if (size == entry.size) Sha256.ofFile(target) else ""
    if (size != entry.size || sha != entry.sha256) {
        throw BatchCommitRefusal("stored visible '${entry.name}' does not hold the staged bytes after the move")
    }
    mark.targetPublished = true
}

private fun revalidateBlob(entry: PreparedCapture, blobDir: Path) {
    val blob = blobDir.resolve(entry.sha256)
    if (!Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) {
        throw BatchCommitRefusal(
            "the digest address of '${entry.name}' holds no capture: refusing a record that resolves nowhere",
        )
    }
    if (!readAttributesNoFollow(blob).isRegularFile) {
        throw BatchCommitRefusal("the digest address of '${entry.name}' is not a regular stored file")
    }
    val size = Files.size(blob)
    val sha = if (size == entry.size) Sha256.ofFile(blob) else ""
    if (size != entry.size || sha != entry.sha256) {
        throw BatchCommitRefusal("the digest address of '${entry.name}' does not hold the bytes its name promises")
    }
}

private fun sweepBlobs(
    store: RetainedCaptureStore,
    blobDir: Path,
    occupied: List<Path>,
    takeBack: TakeBackCollector,
    cause: Throwable,
) {
    for (blob in occupied) {
        when (store.adoptionOf(blobDir, blob.fileName.toString())) {
            BlobAdoption.ADOPTED -> continue
            BlobAdoption.UNCERTAIN -> takeBack.conserved.add(blob)
            BlobAdoption.UNOWNED -> storeRemoveQuietly(store, blob, takeBack, cause)
        }
    }
}

/**
 * Removes the stashed previous visibles after a committed batch, without touching
 * its verdict.
 *
 * Every backup is attempted even when one removal fails: the failures are collected
 * with the first one first and the rest suppressed after it, and the leftover paths
 * travel with it. A null answer means nothing stayed behind; anything else is a
 * commitment that succeeded with cleanup still pending, never a failure.
 */
private fun sweepBackupsQuietly(store: RetainedCaptureStore, attempt: CommitAttempt): PendingSweep? {
    val failures = mutableListOf<Exception>()
    val pending = mutableListOf<Path>()
    for (mark in attempt.published) {
        val backup = mark.backup ?: continue
        try {
            store.removePath(backup)
        } catch (failure: Exception) {
            failures.add(failure)
            pending.add(backup)
        }
    }
    if (failures.isEmpty()) return null
    val cause = failures.first()
    failures.drop(1).forEach { cause.addSuppressed(it) }
    return PendingSweep(residue = pending.toList(), cause = cause)
}

private data class PendingSweep(val residue: List<Path>, val cause: Exception)

/**
 * Releases one digest address this attempt occupied but never registered, after a
 * preparation that failed past the blob placement.
 *
 * Only the attempt's own address is ever a candidate: an address another capture
 * held already — or won concurrently — is never this attempt's to remove. The
 * index decides under the same namespace exclusion as the commitment that takes
 * back — [batchLockFor] guards the decision exactly as it guards [commitBatch]
 * and [abandonBatch] — so a release racing a commitment never disagrees with it
 * about who owns the address: an adopted address stays readable, an unowned one
 * goes back, and one no readable index proves unowned is conserved and named,
 * never removed on suspicion. A removal that fails attaches to [cause] after it
 * instead of replacing it.
 */
fun RetainedCaptureStore.releaseOccupied(blobDir: Path, blob: Path, cause: Throwable): BatchTakeBack {
    val guard = batchLockFor(blobDir)
    guard.lock()
    try {
        val takeBack = TakeBackCollector()
        when (adoptionOf(blobDir, blob.fileName.toString())) {
            BlobAdoption.ADOPTED -> Unit
            BlobAdoption.UNCERTAIN -> takeBack.conserved.add(blob)
            BlobAdoption.UNOWNED -> storeRemoveQuietly(this, blob, takeBack, cause)
        }
        return BatchTakeBack(takeBack.residue.toList(), takeBack.conserved.toList())
    } finally {
        guard.unlock()
    }
}

private fun storeRemoveQuietly(
    store: RetainedCaptureStore,
    path: Path,
    takeBack: TakeBackCollector,
    cause: Throwable,
) {
    try {
        store.removePath(path)
    } catch (cleanupFailure: Exception) {
        cause.addSuppressed(cleanupFailure)
        takeBack.residue.add(path)
    }
}

private fun requireInsideRetention(path: Path, retentionRoot: Path, what: String) {
    if (!path.toRealPath().startsWith(retentionRoot)) {
        throw BatchCommitRefusal("$what resolves outside the retention root")
    }
}

private fun readAttributesNoFollow(path: Path): BasicFileAttributes =
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

private class PublishedMark(
    val entry: PreparedCapture,
    val backup: Path?,
    var targetPublished: Boolean,
)

private class CommitAttempt {
    val recordsWritten = mutableListOf<Path>()
    val published = mutableListOf<PublishedMark>()
}

private class TakeBackCollector {
    val residue = mutableListOf<Path>()
    val conserved = mutableListOf<Path>()
}

/**
 * One lock per digest zone. The entries are never removed: a namespace is the zone
 * of one run and stage, so the map grows with retained runs, and each entry is one
 * lock — keeping it is what keeps two commitments of one zone from interleaving
 * after the zone is gone.
 */
private val batchLocks = ConcurrentHashMap<String, ReentrantLock>()

private fun batchLockFor(namespace: Path): ReentrantLock =
    batchLocks.computeIfAbsent(namespace.toAbsolutePath().normalize().toString()) { ReentrantLock() }
