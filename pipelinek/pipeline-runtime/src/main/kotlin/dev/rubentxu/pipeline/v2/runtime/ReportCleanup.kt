package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.events.HtmlReportFailed
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/** A cleanup failure kept after the cause it could not replace. */
internal class HtmlCleanupFailure(cause: Exception) : Exception("cleanup failed (${cause.javaClass.simpleName})", cause)

/** Runs [cleanup], attaching any failure to [original] instead of replacing it. */
internal inline fun suppressCleanupFailure(original: Exception, cleanup: () -> Unit) {
    try {
        cleanup()
    } catch (failure: Exception) {
        original.addSuppressed(HtmlCleanupFailure(failure))
    }
}

/**
 * The cleanup of one refused publication: the zone and the staging snapshot in,
 * the preserved cause out.
 *
 * A refused publication may leave two things behind: the staging snapshot it
 * staged from and the capture zone it captured into. Both are removed here,
 * staging first through the caller's cleanup and then the zone through
 * discard, because the zone belongs to that publication alone and the
 * snapshot was never the caller's to keep. A removal that fails is suppressed
 * onto the cause that stopped the publication and reported after it in the
 * refusal reason: replacing the primary cause would tell the reader the
 * cleanup failed instead of why the publication did, and dropping the
 * secondary failure would hide residue that is still on disk. This object
 * performs the removals and builds the failure event; appending that event
 * stays with the adapter that owns the sink.
 */
internal object ReportCleanup {

    /**
     * What the cleanup of a refused publication left: [cause] kept first and
     * untouched, [secondaryFailures] naming every suppressed failure after it
     * in the order the removals were attempted.
     */
    data class CleanupResult(
        val cause: Exception,
        val secondaryFailures: String,
    ) {

        /** The refusal reason: the primary cause first, each secondary failure after it. */
        fun refusalMessage(reportName: String): String =
            "publishHTML '$reportName' failed: ${cause.message}$secondaryFailures"
    }

    /**
     * Removes the tree at [path] deepest first, so children go before the
     * directories that hold them.
     *
     * A missing path is already removed and stays a no-op. Links are removed
     * themselves and never followed, so a staged tree cannot delete outside
     * itself.
     */
    fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    /**
     * Removes what a refused publication captured into [zoneDir].
     *
     * The zone belongs to that publication alone, so nothing retained from it
     * may survive the refusal.
     */
    fun discardZone(zoneDir: Path) {
        deleteTree(zoneDir)
    }

    /**
     * Cleans up after the failure [cause]: removes [staging] through
     * [cleanup] when there is one, then [zoneDir] through [discard].
     *
     * Both removals are attempted in that order even when the first fails, so
     * one removal failure never spares the other residue. Every removal
     * failure is suppressed onto [cause] wrapped as a cleanup failure, and
     * the returned result names each suppressed failure after the primary
     * cause: the cause that stopped the publication stays first and
     * untouched, because it is the reason the reader needs.
     */
    fun cleanupAfterFailure(
        cause: Exception,
        staging: Path?,
        zoneDir: Path,
        cleanup: (Path) -> Unit,
        discard: (Path) -> Unit = ::discardZone,
    ): CleanupResult {
        staging?.let { suppressCleanupFailure(cause) { cleanup(it) } }
        suppressCleanupFailure(cause) { discard(zoneDir) }
        val secondaryFailures = cause.suppressed.joinToString("") {
            if (it is HtmlCleanupFailure) "; cleanup failed (${it.cause?.javaClass?.simpleName})"
            else "; secondary failure (${it.javaClass.simpleName})"
        }
        return CleanupResult(cause = cause, secondaryFailures = secondaryFailures)
    }

    /**
     * The refusal that names why [runIdString] cannot name its reports root,
     * or `null` when it can.
     *
     * The phrasing lives with durable naming, so every adapter that names a
     * durable location refuses an unnameable identity in the same words.
     */
    fun identityRefusal(runIdString: String): String? = unnameableRunIdReason(runIdString, "publish")

    /**
     * The failed-report event for one refusal.
     *
     * Every refusal announces the same shape; building it here keeps that
     * shape in one place while appending it stays with the caller that owns
     * the sink.
     */
    fun failedEvent(
        runIdString: String,
        stageName: String,
        input: PublishHtmlInput,
        reason: String,
        failureKind: FailureKind,
    ): HtmlReportFailed =
        HtmlReportFailed(
            eventId = UUID.randomUUID().toString(),
            runId = runIdString,
            sequence = 0L,
            occurredAt = Instant.now(),
            stageName = stageName,
            reportName = input.name,
            reportDir = input.reportDir,
            failureKind = failureKind,
            reason = reason,
        )
}
