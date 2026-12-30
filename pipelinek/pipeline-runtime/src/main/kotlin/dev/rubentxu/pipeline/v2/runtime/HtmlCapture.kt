package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.events.HtmlReportEntry
import java.io.File
import java.nio.file.Path

/**
 * The capture of one staged publication: the staged files and the archive
 * adapter in, the receipts or the failure out.
 *
 * Ownership of the staging snapshot transfers to this capture when it is
 * invoked. The adapter commits the staged batch; the receipts it mints are
 * then judged against [PublishHtmlLimits] again, because what counts against
 * the publication ceiling is what the store retained, not what the selection
 * measured. On a receipt the snapshot has already been removed through
 * [cleanup], and a removal that fails turns the receipt into a failure
 * instead of announcing a publication whose staging stayed behind. On a
 * failure the cause is preserved untouched and first — a removal failure is
 * suppressed onto it, never substituted for it — and removing the snapshot
 * is attempted before the failure is handed back, so a failed capture
 * leaves no staging behind when the removal itself works.
 *
 * The zone the adapter captured into is not this capture's to remove: a
 * failure hands the cause back and the caller discards the zone and emits
 * the refusal, so the compensation stays with the publication that owns
 * the zone.
 */
internal object HtmlCapture {

    /** The closed answer of one capture: the receipts, or the preserved failure. */
    sealed interface Outcome {

        /**
         * The batch committed and the snapshot is gone.
         *
         * [pendingCleanup] names what a committed batch could not take back:
         * the captures stay valid either way, and the residue travels with
         * the publication instead of being dropped.
         */
        data class Receipt(
            val entries: List<HtmlReportEntry>,
            val entryPoints: List<String>,
            val pendingCleanup: List<Path>,
        ) : Outcome

        /** Nothing was published: [cause] kept first, [kind] its classification. */
        data class Failure(
            val cause: Exception,
            val kind: FailureKind,
        ) : Outcome
    }

    private const val INDEX_ENTRY = "index.html"

    /**
     * Captures [staged] from [snapshot] through [adapter] under [limits].
     *
     * [cleanup] removes the snapshot: it runs once on the receipt path, and
     * once more, suppressed onto the cause, when the capture fails — so a
     * first removal failure is retried before the failure is announced,
     * exactly as the publication announced it before this seam existed.
     */
    fun capture(
        adapter: ArchiveArtifactsOperationsAdapter,
        snapshot: Path,
        staged: List<Path>,
        limits: PublishHtmlLimits,
        cleanup: (Path) -> Unit,
    ): Outcome = try {
        val captured = adapter.captureAll(snapshot, staged)
        val receipts = captured.receipts
        val pendingCleanup = captured.pendingCleanup.toList()
        var total = 0L
        for (receipt in receipts) {
            if (receipt.size > limits.maxFileBytes || receipt.size > limits.maxTotalBytes - total) {
                throw ArchiveCaptureRefusal("captured receipt exceeds the publication byte limit")
            }
            total += receipt.size
        }
        if (receipts.size > limits.maxFiles) {
            throw ArchiveCaptureRefusal("captured receipts exceed the publication file limit")
        }
        val entries = receipts.map {
            HtmlReportEntry(
                relPath = it.name.value.replace(File.separatorChar, '/'),
                sha256 = it.blobId.value,
                sizeBytes = it.size,
                captureId = it.captureId.value,
            )
        }.sortedBy { it.relPath }
        // The viewer's door is the `index.html` the author wrote; none is written for
        // them, so a bundle without one has no entry point and is listed from `entries`.
        val entryPoints = entries.filter { it.relPath == INDEX_ENTRY }.map { it.relPath }
        try {
            cleanup(snapshot)
        } catch (e: Exception) {
            throw HtmlCleanupFailure(e)
        }
        Outcome.Receipt(entries = entries, entryPoints = entryPoints, pendingCleanup = pendingCleanup)
    } catch (e: ArchiveCaptureRefusal) {
        suppressCleanupFailure(e) { cleanup(snapshot) }
        Outcome.Failure(cause = e, kind = FailureKind.SCRIPT)
    } catch (e: Exception) {
        suppressCleanupFailure(e) { cleanup(snapshot) }
        Outcome.Failure(cause = e, kind = FailureKind.INFRASTRUCTURE)
    }
}
