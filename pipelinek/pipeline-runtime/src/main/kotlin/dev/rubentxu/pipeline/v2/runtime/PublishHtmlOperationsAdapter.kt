package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.runtime.durable.WorkspaceResolver
import dev.rubentxu.pipeline.v2.artefacts.local.AntStyleGlob
import dev.rubentxu.pipeline.v2.artefacts.local.GlobSelectionLimitExceeded
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.HtmlReportEntry
import dev.rubentxu.pipeline.v2.events.HtmlReportFailed as HtmlReportFailedEvent
import dev.rubentxu.pipeline.v2.events.HtmlReportPublished
import dev.rubentxu.pipeline.v2.events.HtmlReportSkipped
import dev.rubentxu.pipeline.v2.events.NullEventSink
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.UUID

internal class HtmlCleanupFailure(cause: Exception) : Exception("cleanup failed (${cause.javaClass.simpleName})", cause)

internal inline fun suppressCleanupFailure(original: Exception, cleanup: () -> Unit) {
    try {
        cleanup()
    } catch (failure: Exception) {
        original.addSuppressed(HtmlCleanupFailure(failure))
    }
}

/**
 * The ceilings of one publication: how many files, how many bytes in one file and how many
 * bytes in all. A match over any of them is refused whole, never truncated.
 */
data class PublishHtmlLimits(
    val maxFiles: Int = 5_000,
    val maxFileBytes: Long = 128L * 1024 * 1024,
    val maxTotalBytes: Long = 512L * 1024 * 1024,
)

/**
 * Production adapter for [PublishHtmlOperations].
 *
 * A publication is captured with the primitives `core.archiveArtifacts` already owns —
 * digest-addressed write-once blobs and one retained record per capture identity — in a
 * capture zone named after the report and an opaque publication identity, under the
 * retention tree (`<controlDirRoot>/artefacts/<runId>/<zone>/`). The zone is a SIBLING of
 * the stage workspace, so `WorkspaceResolver.cleanupAfterComplete()` does not destroy it,
 * and no store or manifest of its own exists: the `HtmlReportPublished` event is the
 * manifest, and each entry is read back with `RetainedCaptureStore.open(captureId)`.
 *
 * The adapter is the ONLY place that:
 * - reads workspace files matching the glob and refuses what must not be published
 *   (symbolic links, more files or bytes than the limits allow),
 * - hands the files to the capture primitives with their original bytes and relative paths,
 * - emits `HtmlReportPublished` / `HtmlReportSkipped` / `HtmlReportFailed` events.
 *
 * The handler reaches ONLY [PublishHtmlOperations] via the
 * [PUBLISH_HTML_OPERATIONS_CAPABILITY] typed seam.
 *
 * Reference: jenkinsci/htmlpublisher-plugin master `HtmlPublisher.archiveReports()`.
 * Pipeline-K deviations: no symlink alternative (rejected for cross-platform
 * portability), no `keepAll` run-overlap (rejected until a retention policy is decided),
 * and no `index.html` written over or beside the original files.
 */
class PublishHtmlOperationsAdapter(
    private val runIdString: String,
    private val stageIdentity: StageIdentity,
    private val controlDirRoot: Path,
    private val eventSink: EventSink,
    /** Optional project-workspace override (--workspace). */
    private val workspaceBase: Path? = null,
    /**
     * The shared execution location. `null` keeps the previous
     * reconstruction for direct construction; the bridge always supplies it and
     * retiring the fallback is.
*/
    private val executionLocation: dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation? = null,
    /** The ceilings a publication may not exceed. */
    private val limits: PublishHtmlLimits = PublishHtmlLimits(),
) : PublishHtmlOperations {

    /**
     * The directory `reportDir` is resolved against.
     * The report directory is a user path, so it anchors on
     * CURRENT_DIRECTORY and a `dir(...)` scope moves it. With no scope this is
     * the stage workspace — what the private resolver returned — so behaviour
     * at the root is unchanged. The published archive is a separate durable
     * store under `controlDirRoot/artefacts/...`.
*/
    private fun sourceRoot(resolver: WorkspaceResolver): Path {
        val shared = executionLocation?.cwd
        if (shared != null) {
            Files.createDirectories(shared)
            return shared
        }
        return resolver.ensureCreated(resolver.resolve(stageIdentity.name, stageIdentity.index))
    }

    override fun publish(input: PublishHtmlInput): PublishHtmlResult = publishWithSelection(input) { reportDir ->
        AntStyleGlob(input.reportFiles).matchBounded(reportDir, emptyList(), true, limits.maxFiles)
    }

    internal fun publishWithSelection(input: PublishHtmlInput, select: (Path) -> List<Path>): PublishHtmlResult {
        publishRefusal(input)?.let { return it }
        // keepAll has NO interpreter: no retention decision exists that could give it a
        // meaning, and a declared-but-dropped policy is a silent lie, so a request that
        // sets it is rejected instead of honoured-and-ignored.
        if (input.keepAll) {
            return refuse(
                input,
                "publishHTML keepAll=true is not supported by the runtime " +
                    "(every publication is an immutable capture and no retention policy is decided)",
                FailureKind.SCRIPT,
            )
        }
        val resolver = WorkspaceResolver(controlDirRoot, workspaceBase)
        val workspaceRoot = sourceRoot(resolver)

        // Defense-in-depth: re-validate reportDir even though PublishHtmlInput's
        // init block already forbids ".." segments and absolute paths.
        val reportDir = workspaceRoot.resolve(input.reportDir).normalize()
        if (!reportDir.startsWith(workspaceRoot)) {
            return refuse(input, "reportDir '${input.reportDir}' escapes workspace", FailureKind.SCRIPT)
        }

        // The directory is looked at BEFORE it is resolved: `toRealPath()` throws for a
        // missing directory and for an unreadable one alike, so asking it first would
        // make `allowMissing` swallow a refused access. Only "no such file" is absence.
        val attributes = try {
            Files.readAttributes(reportDir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return missingDirectory(input)
        } catch (e: IOException) {
            return refuse(
                input,
                "reportDir '${input.reportDir}' cannot be read: ${e.message}",
                FailureKind.INFRASTRUCTURE,
            )
        }
        // `Files.walk` does not follow links, and neither does the capture: a symlinked
        // reportDir would still let the script author expose files they did not intend to.
        if (attributes.isSymbolicLink) {
            return refuse(
                input,
                "reportDir '$reportDir' is a symlink; refusing to follow symlinks",
                FailureKind.SCRIPT,
            )
        }
        if (!attributes.isDirectory) {
            return refuse(input, "reportDir '${input.reportDir}' is not a directory", FailureKind.SCRIPT)
        }
        // `normalize()` alone does not follow symlinks, so a symlinked ancestor pointing
        // outside the workspace would slip past the lexical check above.
        val workspaceRootReal: Path = try {
            workspaceRoot.toRealPath()
        } catch (e: IOException) {
            return refuse(
                input,
                "workspace root cannot be resolved to a real path: ${e.message}",
                FailureKind.INFRASTRUCTURE,
            )
        }
        val reportDirReal: Path = try {
            reportDir.toRealPath()
        } catch (e: IOException) {
            return refuse(
                input,
                "reportDir '${input.reportDir}' cannot be resolved to a real path: ${e.message}",
                FailureKind.INFRASTRUCTURE,
            )
        }
        if (!reportDirReal.startsWith(workspaceRootReal)) {
            return refuse(
                input,
                "reportDir '${input.reportDir}' resolves to '$reportDirReal' which escapes the workspace " +
                    "(real path '$workspaceRootReal'); refusing to follow symlinks",
                FailureKind.SCRIPT,
            )
        }

        val matched: List<Path> = try {
            select(reportDir)
        } catch (e: GlobSelectionLimitExceeded) {
            return refuse(input, "reportFiles glob '${input.reportFiles}' failed: ${e.message}", FailureKind.SCRIPT)
        } catch (e: java.io.UncheckedIOException) {
            return refuse(input, "reportFiles glob '${input.reportFiles}' cannot be read: ${e.cause?.message}", FailureKind.INFRASTRUCTURE)
        } catch (e: IOException) {
            return refuse(input, "reportFiles glob '${input.reportFiles}' cannot be read: ${e.message}", FailureKind.INFRASTRUCTURE)
        } catch (e: IllegalArgumentException) {
            return refuse(input, "reportFiles glob '${input.reportFiles}' failed: ${e.message}", FailureKind.SCRIPT)
        }
        if (matched.isEmpty()) {
            if (input.allowMissing) return skip(input, PublishHtmlSkipReason.NO_FILES_MATCHED)
            return refuse(
                input,
                "reportFiles glob '${input.reportFiles}' matched no files under '${input.reportDir}'",
                FailureKind.SCRIPT,
            )
        }
        try {
            publishLimitRefusal(matched)?.let { return refuse(input, it, FailureKind.SCRIPT) }
        } catch (e: IOException) {
            return refuse(input, "report files cannot be read: ${e.message}", FailureKind.INFRASTRUCTURE)
        }

        return capture(input, reportDir, matched)
    }

    /** Skip with the missing-directory reason when `allowMissing` allows it, a failure otherwise. */
    private fun missingDirectory(input: PublishHtmlInput): PublishHtmlResult {
        if (input.allowMissing) return skip(input, PublishHtmlSkipReason.DIRECTORY_MISSING)
        return refuse(input, "reportDir '${input.reportDir}' does not exist", FailureKind.SCRIPT)
    }

    private fun skip(input: PublishHtmlInput, reason: PublishHtmlSkipReason): PublishHtmlSkipped {
        eventSink.append(
            HtmlReportSkipped(
                eventId = UUID.randomUUID().toString(),
                runId = runIdString,
                sequence = 0L,
                occurredAt = Instant.now(),
                stageName = stageIdentity.name,
                reportName = input.name,
                reportDir = input.reportDir,
                reason = reason.name,
            ),
        )
        return PublishHtmlSkipped(reason)
    }

    private fun refuse(input: PublishHtmlInput, reason: String, kind: FailureKind): PublishHtmlFailed {
        eventSink.append(htmlReportFailedEvent(input, reason, kind))
        return PublishHtmlFailed(kind, reason)
    }

    /**
     * The reason this match cannot be published, or null when it can: a symbolic link
     * carries bytes from wherever it points, and a publication has a ceiling on how many
     * files and bytes it holds, so a runaway directory is refused instead of captured.
     */
    private fun publishLimitRefusal(matched: List<Path>): String? {
        if (matched.size > limits.maxFiles) {
            return "the report matches ${matched.size} files, over the limit of ${limits.maxFiles} per publication"
        }
        var total = 0L
        for (file in matched) {
            if (Files.isSymbolicLink(file)) {
                return "reportDir contains symlink at '$file'; refusing for safety"
            }
            val size = Files.size(file)
            if (size > limits.maxFileBytes) {
                return "'$file' holds $size bytes, over the limit of ${limits.maxFileBytes} per file"
            }
            total += size
            if (total > limits.maxTotalBytes) {
                return "the report holds more than ${limits.maxTotalBytes} bytes in total, over the limit per publication"
            }
        }
        return null
    }

    internal fun capture(
        input: PublishHtmlInput,
        reportDir: Path,
        matched: List<Path>,
        cleanup: (Path) -> Unit = ::deleteTree,
        openSource: (Path) -> java.io.InputStream = { Files.newInputStream(it, LinkOption.NOFOLLOW_LINKS) },
    ): PublishHtmlResult {
        val publicationId = UUID.randomUUID().toString()
        val zone = "html-" + PublishHtmlSanitiser.sanitize(input.name, input.escapeUnderscores)
            .take(MAX_ZONE_LABEL) + "-" + publicationId
        val captureAdapter = ArchiveArtifactsOperationsAdapter(
            runIdString = runIdString,
            stageIdentity = StageIdentity(name = zone, index = stageIdentity.index),
            controlDirRoot = controlDirRoot,
            eventSink = NullEventSink,
            workspaceBase = workspaceBase,
        )
        var staging: Path? = null
        val published = try {
            Files.createDirectories(controlDirRoot)
            val snapshot = Files.createTempDirectory(controlDirRoot, ".html-capture-")
            staging = snapshot
            val staged = stageWithinLimits(reportDir, matched, snapshot, openSource)
            val receipts = captureAdapter.captureAll(snapshot, staged)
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
            val targetPath = WorkspaceResolver(controlDirRoot, workspaceBase)
                .resolveArchiveDir(runIdString, zone).toString()
            try {
                cleanup(snapshot)
            } catch (e: Exception) {
                throw HtmlCleanupFailure(e)
            }
            staging = null
            PublishHtmlPublished(
                entries = entries,
                targetPath = targetPath,
                publicationId = publicationId,
                entryPoints = entryPoints,
            )
        } catch (e: Exception) {
            staging?.let { suppressCleanupFailure(e) { cleanup(it) } }
            suppressCleanupFailure(e) { discardZone(zone) }
            val kind = if (e is ArchiveCaptureRefusal) FailureKind.SCRIPT else FailureKind.INFRASTRUCTURE
            val secondaryFailures = e.suppressed.joinToString("") {
                if (it is HtmlCleanupFailure) "; cleanup failed (${it.cause?.javaClass?.simpleName})"
                else "; secondary failure (${it.javaClass.simpleName})"
            }
            return refuse(input, "publishHTML '${input.name}' failed: ${e.message}$secondaryFailures", kind)
        }
        eventSink.append(
            HtmlReportPublished(
                eventId = UUID.randomUUID().toString(),
                runId = runIdString,
                sequence = 0L,
                occurredAt = Instant.now(),
                stageName = stageIdentity.name,
                reportName = input.name,
                reportDir = input.reportDir,
                entries = published.entries,
                targetPath = published.targetPath,
                publicationId = published.publicationId,
                format = BUNDLE_FORMAT,
                entryPoints = published.entryPoints,
            ),
        )
        return published
    }

    internal fun stageWithinLimits(
        root: Path,
        matched: List<Path>,
        staging: Path,
        openSource: (Path) -> java.io.InputStream = { Files.newInputStream(it, LinkOption.NOFOLLOW_LINKS) },
    ): List<Path> {
        return try {
            stageFiles(root, matched, staging, openSource)
        } catch (e: Exception) {
            suppressCleanupFailure(e) { deleteTree(staging) }
            throw e
        }
    }

    private fun stageFiles(
        root: Path,
        matched: List<Path>,
        staging: Path,
        openSource: (Path) -> java.io.InputStream,
    ): List<Path> {
        if (matched.size > limits.maxFiles) throw ArchiveCaptureRefusal("report exceeds the file limit")
        var total = 0L
        return matched.map { source ->
            val target = staging.resolve(root.relativize(source))
            Files.createDirectories(target.parent)
            var fileBytes = 0L
            openSource(source).use { input ->
                Files.newOutputStream(target).use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val remaining = minOf(limits.maxFileBytes - fileBytes, limits.maxTotalBytes - total)
                        val readSize = if (remaining >= buffer.size) buffer.size else (remaining.coerceAtLeast(0) + 1).toInt()
                        val count = input.read(buffer, 0, readSize)
                        if (count < 0) break
                        if (count.toLong() > remaining) {
                            throw ArchiveCaptureRefusal("report exceeds the byte limit during capture")
                        }
                        output.write(buffer, 0, count)
                        fileBytes += count
                        total += count
                    }
                }
            }
            target
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    /** Removes what a refused publication captured: the zone belongs to that publication alone. */
    private fun discardZone(zone: String) {
        val zoneDir = WorkspaceResolver(controlDirRoot, workspaceBase).resolveArchiveDir(runIdString, zone)
        if (!Files.exists(zoneDir, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(zoneDir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    /**
     * The typed refusal when this run identity cannot name its reports root.
     *
     * The reports root is named after the run, so the identity has to be able to
     * name it. An identity that cannot is refused here, at the border of the
     * operation and with the reason stated, instead of being folded onto
     * another run's reports directory.
     */
    private fun publishRefusal(input: PublishHtmlInput): PublishHtmlResult? {
        val reason = unnameableRunIdReason(runIdString, "publish") ?: return null
        eventSink.append(htmlReportFailedEvent(input, reason, FailureKind.USER))
        return PublishHtmlFailed(FailureKind.USER, reason)
    }

    private fun htmlReportFailedEvent(
        input: PublishHtmlInput,
        reason: String,
        failureKind: FailureKind,
    ): HtmlReportFailedEvent =
        HtmlReportFailedEvent(
            eventId = UUID.randomUUID().toString(),
            runId = runIdString,
            sequence = 0L,
            occurredAt = Instant.now(),
            stageName = stageIdentity.name,
            reportName = input.name,
            reportDir = input.reportDir,
            failureKind = failureKind,
            reason = reason,
        )

    private companion object {
        const val BUNDLE_FORMAT = "html-bundle/1"
        const val INDEX_ENTRY = "index.html"
        const val MAX_ZONE_LABEL = 64
    }
}
