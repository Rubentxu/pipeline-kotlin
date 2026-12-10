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
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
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
 *   (symbolic links, entries that are not regular files, more files or bytes than
 *   the limits allow),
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
open class PublishHtmlOperationsAdapter(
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
        // The entries the selection cannot publish are refused with their cause, and that
        // refusal comes BEFORE the absence check: an entry that cannot be captured is not
        // an absence, so `allowMissing` does not turn it into a skip.
        val unpublishable = try {
            unpublishableRefusal(input, reportDir)
        } catch (e: IOException) {
            return refuse(input, "reportDir '${input.reportDir}' cannot be read: ${e.message}", FailureKind.INFRASTRUCTURE)
        }
        if (unpublishable != null) return refuse(input, unpublishable, FailureKind.SCRIPT)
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

    /**
     * The refusal that names the entry the publication cannot capture, or null when
     * every entry of the tree can be captured.
     *
     * The cause travels with the entry: a reader who is told that a symlink was refused
     * knows which tree to fix, and one who is told only that the report failed has to
     * go and look for it.
     */
    private fun unpublishableRefusal(input: PublishHtmlInput, reportDir: Path): String? {
        val unpublishable = unpublishableEntries(reportDir)
        if (unpublishable.isEmpty()) return null
        val first = unpublishable.first()
        val more = if (unpublishable.size > 1) " and ${unpublishable.size - 1} more" else ""
        return "reportDir '${input.reportDir}' contains ${first.kind} at '${first.path}'$more; " +
            "publishHTML captures regular files and refuses a report tree that holds an entry it cannot capture"
    }

    /**
     * The entries of the tree that the publication cannot capture.
     *
     * A publication captures regular files. A directory is a container: the walk
     * descends it and the files under it are captured with their relative paths,
     * so a directory is admitted by what it holds. Every other entry — a symbolic
     * link, a fifo, a socket, a device — carries no bytes this publication may
     * capture, and the selection leaves it out of the manifest without saying so;
     * naming it here is what turns that silence into a cause.
     */
    private fun unpublishableEntries(reportDir: Path): List<UnpublishableEntry> {
        val unpublishable = mutableListOf<UnpublishableEntry>()
        try {
            Files.walk(reportDir).use { stream ->
                stream.forEach { path ->
                    val attributes = Files.readAttributes(
                        path,
                        BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    )
                    if (attributes.isRegularFile || attributes.isDirectory) return@forEach
                    unpublishable += UnpublishableEntry(
                        path = path,
                        kind = if (attributes.isSymbolicLink) "symlink" else "special file",
                    )
                }
            }
        } catch (e: java.io.UncheckedIOException) {
            throw IOException(e.cause?.message ?: e.message, e)
        }
        return unpublishable.sortedBy { it.path.toString() }
    }

    /** One entry of the tree that the publication cannot capture, and what it is. */
    private data class UnpublishableEntry(val path: Path, val kind: String)

    /**
     * The archive capture the publication is secured with, in its single-use zone.
     *
     * The seam exists so a test can drive the capture into its committed-with-pending
     * state — after a preparation no file-store fault can still fail — deterministically,
     * with no timing involved.
     */
    internal open fun captureAdapter(zone: String): ArchiveArtifactsOperationsAdapter =
        ArchiveArtifactsOperationsAdapter(
            runIdString = runIdString,
            stageIdentity = StageIdentity(name = zone, index = stageIdentity.index),
            controlDirRoot = controlDirRoot,
            eventSink = NullEventSink,
            workspaceBase = workspaceBase,
        )

    internal fun capture(
        input: PublishHtmlInput,
        reportDir: Path,
        matched: List<Path>,
        cleanup: (Path) -> Unit = ::deleteTree,
        openSource: ((Path) -> InputStream)? = null,
        allowSecureDirectoryStream: Boolean = true,
    ): PublishHtmlResult {
        val publicationId = UUID.randomUUID().toString()
        val zone = "html-" + PublishHtmlSanitiser.sanitize(input.name, input.escapeUnderscores)
            .take(MAX_ZONE_LABEL) + "-" + publicationId
        val captureAdapter = captureAdapter(zone)
        var staging: Path? = null
        val published = try {
            Files.createDirectories(controlDirRoot)
            val snapshot = Files.createTempDirectory(controlDirRoot, ".html-capture-")
            staging = snapshot
            val staged = stageWithinLimits(
                root = reportDir,
                matched = matched,
                staging = snapshot,
                allowSecureDirectoryStream = allowSecureDirectoryStream,
                openSource = openSource,
            )
            // The batch committed when this returns: the receipts resolve, and any
            // backup the commitment could not remove stays on disk as a stashed
            // dotfile inside the single-use zone — the captures stay valid either
            // way, and the zone is never reused. The declared residue travels with
            // the publication instead of being dropped: the caller announces what
            // stayed behind.
            val captured = captureAdapter.captureAll(snapshot, staged)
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
                pendingCleanup = pendingCleanup,
            )
        } catch (e: ArchiveCaptureRefusal) {
            return handleCaptureFailure(input, e, FailureKind.SCRIPT, staging, zone, cleanup)
        } catch (e: Exception) {
            return handleCaptureFailure(input, e, FailureKind.INFRASTRUCTURE, staging, zone, cleanup)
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
        openSource: ((Path) -> InputStream)? = null,
    ): List<Path> = stageWithinLimits(
        root = root,
        matched = matched,
        staging = staging,
        allowSecureDirectoryStream = true,
        openSource = openSource,
    )

    internal fun stageWithinLimits(
        root: Path,
        matched: List<Path>,
        staging: Path,
        allowSecureDirectoryStream: Boolean,
        openSource: ((Path) -> InputStream)? = null,
    ): List<Path> {
        return try {
            stageFiles(root, matched, staging, allowSecureDirectoryStream, openSource)
        } catch (e: Exception) {
            suppressCleanupFailure(e) { deleteTree(staging) }
            throw e
        }
    }

    private fun stageFiles(
        root: Path,
        matched: List<Path>,
        staging: Path,
        allowSecureDirectoryStream: Boolean,
        openSource: ((Path) -> InputStream)?,
    ): List<Path> {
        if (matched.size > limits.maxFiles) throw ArchiveCaptureRefusal("report exceeds the file limit")
        val resolver = WorkspaceResolver(controlDirRoot, workspaceBase)
        val workspaceRoot = sourceRoot(resolver).normalize()
        val normalizedReportDir = root.normalize()
        val workspaceAttrs = Files.readAttributes(workspaceRoot, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (workspaceAttrs.isSymbolicLink || !workspaceAttrs.isDirectory) {
            throw ArchiveCaptureRefusal("workspace root '$workspaceRoot' is a symlink or not a directory; refusing symlinks")
        }
        if (!normalizedReportDir.startsWith(workspaceRoot)) {
            throw ArchiveCaptureRefusal("reportDir '$root' escapes workspace")
        }
        val workspaceRootReal = workspaceRoot.toRealPath()
        val reportDirReal = normalizedReportDir.toRealPath()
        if (!reportDirReal.startsWith(workspaceRootReal)) {
            throw ArchiveCaptureRefusal("reportDir '$root' resolves outside workspace '$workspaceRootReal'")
        }
        var total = 0L
        return matched.map { source ->
            val normalizedSource = source.normalize()
            val relative = normalizedReportDir.relativize(normalizedSource)
            if (relative.nameCount == 0 || relative.isAbsolute || relative.startsWith("..")) {
                throw ArchiveCaptureRefusal("report source '$source' escapes reportDir '$root'")
            }
            val target = staging.resolve(relative)
            var fileBytes = 0L
            val opened = openVerifiedSource(
                workspaceRoot = workspaceRoot,
                reportDir = normalizedReportDir,
                source = normalizedSource,
                workspaceRootReal = workspaceRootReal,
                reportDirReal = reportDirReal,
                allowSecureDirectoryStream = allowSecureDirectoryStream,
                customOpen = openSource,
            )
            opened.stream.use { input ->
                Files.createDirectories(target.parent)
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
            if (!opened.anchoredByDescriptor) {
                requireSourceContained(workspaceRoot, normalizedReportDir, normalizedSource, workspaceRootReal, reportDirReal)
            }
            target
        }
    }

    private data class OpenedSource(
        val stream: InputStream,
        val anchoredByDescriptor: Boolean,
    )

    private fun openVerifiedSource(
        workspaceRoot: Path,
        reportDir: Path,
        source: Path,
        workspaceRootReal: Path,
        reportDirReal: Path,
        allowSecureDirectoryStream: Boolean,
        customOpen: ((Path) -> InputStream)?,
    ): OpenedSource {
        if (customOpen != null) {
            requireSourceContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
            val stream = customOpen(source)
            try {
                requireSourceContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
            } catch (e: Exception) {
                suppressCleanupFailure(e) { stream.close() }
                throw e
            }
            return OpenedSource(stream = stream, anchoredByDescriptor = false)
        }
        if (allowSecureDirectoryStream) {
            openWithSecureDirectoryStream(workspaceRoot, reportDir, source)?.let { stream ->
                return OpenedSource(stream = stream, anchoredByDescriptor = true)
            }
        }
        // Portable fail-closed fallback when the filesystem does not expose SecureDirectoryStream:
        // verify every segment and real-path containment both before and after opening with NOFOLLOW_LINKS.
        requireSourceContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
        val stream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)
        try {
            requireSourceContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
        } catch (e: Exception) {
            suppressCleanupFailure(e) { stream.close() }
            throw e
        }
        return OpenedSource(stream = stream, anchoredByDescriptor = false)
    }

    private fun handleCaptureFailure(
        input: PublishHtmlInput,
        error: Exception,
        kind: FailureKind,
        staging: Path?,
        zone: String,
        cleanup: (Path) -> Unit,
    ): PublishHtmlFailed {
        staging?.let { suppressCleanupFailure(error) { cleanup(it) } }
        suppressCleanupFailure(error) { discardZone(zone) }
        val secondaryFailures = error.suppressed.joinToString("") {
            if (it is HtmlCleanupFailure) "; cleanup failed (${it.cause?.javaClass?.simpleName})"
            else "; secondary failure (${it.javaClass.simpleName})"
        }
        return refuse(input, "publishHTML '${input.name}' failed: ${error.message}$secondaryFailures", kind)
    }

    private fun openWithSecureDirectoryStream(
        workspaceRoot: Path,
        reportDir: Path,
        source: Path,
    ): InputStream? {
        val rootStream = Files.newDirectoryStream(workspaceRoot)
        val secureRoot = rootStream as? SecureDirectoryStream<Path>
        if (secureRoot == null) {
            rootStream.close()
            return null
        }
        val openedStreams = ArrayDeque<SecureDirectoryStream<Path>>()
        openedStreams.addLast(secureRoot)
        var channel: java.nio.channels.SeekableByteChannel? = null
        try {
            var current: SecureDirectoryStream<Path> = secureRoot
            var currentPath = workspaceRoot
            for (segment in directorySegments(workspaceRoot, reportDir, source)) {
                currentPath = currentPath.resolve(segment)
                current = advanceDirectory(current, segment, currentPath)
                openedStreams.addLast(current)
            }
            channel = openLeafChannel(current, source.fileName, source)
            closeDirectoryStreamsOrThrow(openedStreams)
            return Channels.newInputStream(channel)
        } catch (t: Throwable) {
            channel?.let { ch -> runCatching { ch.close() }.onFailure { t.addSuppressed(it) } }
            closeRemainingStreamsSuppressed(openedStreams, t)
            throw t
        } finally {
            closeRemainingStreamsBestEffort(openedStreams)
        }
    }

    private fun directorySegments(workspaceRoot: Path, reportDir: Path, source: Path): List<Path> {
        val segments = mutableListOf<Path>()
        if (reportDir != workspaceRoot) {
            val reportRel = workspaceRoot.relativize(reportDir)
            for (i in 0 until reportRel.nameCount) {
                val seg = reportRel.getName(i)
                if (seg.toString().isNotEmpty()) segments.add(seg)
            }
        }
        val parentRel = reportDir.relativize(source).parent
        if (parentRel != null) {
            for (i in 0 until parentRel.nameCount) {
                val seg = parentRel.getName(i)
                if (seg.toString().isNotEmpty()) segments.add(seg)
            }
        }
        return segments
    }

    private fun advanceDirectory(
        current: SecureDirectoryStream<Path>,
        segment: Path,
        fullPath: Path,
    ): SecureDirectoryStream<Path> {
        val segAttrs = readAttributesWithDescriptor(current, segment, fullPath)
        if (segAttrs != null) {
            if (segAttrs.isSymbolicLink) {
                throw ArchiveCaptureRefusal("report path '$fullPath' is a symlink; refusing for safety")
            }
            if (!segAttrs.isDirectory) {
                throw ArchiveCaptureRefusal("report path '$fullPath' is not a directory")
            }
        }
        return try {
            current.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS)
        } catch (e: NoSuchFileException) {
            throw e
        } catch (e: AccessDeniedException) {
            throw e
        } catch (_: NotDirectoryException) {
            throw ArchiveCaptureRefusal("report path '$fullPath' is a symlink or not a directory; refusing for safety")
        } catch (e: IOException) {
            if (Files.isSymbolicLink(fullPath) ||
                e.message?.contains("symbolic link", ignoreCase = true) == true
            ) {
                throw ArchiveCaptureRefusal("report path '$fullPath' is a symlink; refusing for safety")
            }
            throw e
        }
    }

    private fun openLeafChannel(
        dir: SecureDirectoryStream<Path>,
        leaf: Path,
        source: Path,
    ): java.nio.channels.SeekableByteChannel {
        val leafAttrs = readAttributesWithDescriptor(dir, leaf, source)
        if (leafAttrs != null) {
            if (leafAttrs.isSymbolicLink) {
                throw ArchiveCaptureRefusal("report source '$source' is a symlink; refusing for safety")
            }
            if (!leafAttrs.isRegularFile) {
                throw ArchiveCaptureRefusal("report source '$source' is not a regular file")
            }
        }
        return try {
            dir.newByteChannel(leaf, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))
        } catch (e: NoSuchFileException) {
            throw e
        } catch (e: AccessDeniedException) {
            throw e
        } catch (e: IOException) {
            if (Files.isSymbolicLink(source) ||
                e.message?.contains("symbolic link", ignoreCase = true) == true
            ) {
                throw ArchiveCaptureRefusal("report source '$source' is a symlink; refusing for safety")
            }
            throw e
        }
    }

    private fun closeDirectoryStreamsOrThrow(openedStreams: ArrayDeque<SecureDirectoryStream<Path>>) {
        while (openedStreams.isNotEmpty()) {
            openedStreams.removeLast().close()
        }
    }

    private fun closeRemainingStreamsSuppressed(
        openedStreams: ArrayDeque<SecureDirectoryStream<Path>>,
        primaryError: Throwable,
    ) {
        while (openedStreams.isNotEmpty()) {
            runCatching { openedStreams.removeLast().close() }.onFailure { primaryError.addSuppressed(it) }
        }
    }

    private fun closeRemainingStreamsBestEffort(openedStreams: ArrayDeque<SecureDirectoryStream<Path>>) {
        while (openedStreams.isNotEmpty()) {
            runCatching { openedStreams.removeLast().close() }
        }
    }

    private fun readAttributesWithDescriptor(
        dir: SecureDirectoryStream<Path>,
        segment: Path,
        fullPath: Path,
    ): BasicFileAttributes? {
        val view = dir.getFileAttributeView(segment, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?: return null
        return try {
            view.readAttributes()
        } catch (e: NoSuchFileException) {
            throw e
        } catch (e: AccessDeniedException) {
            throw e
        } catch (e: IOException) {
            if (Files.isSymbolicLink(fullPath)) {
                throw ArchiveCaptureRefusal("report path '$fullPath' is a symlink; refusing for safety")
            }
            throw e
        }
    }

    private fun requireSourceContained(
        workspaceRoot: Path,
        reportDir: Path,
        source: Path,
        workspaceRootReal: Path,
        reportDirReal: Path,
    ) {
        val wsAttrs = Files.readAttributes(workspaceRoot, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (wsAttrs.isSymbolicLink || !wsAttrs.isDirectory) {
            throw ArchiveCaptureRefusal("workspace root '$workspaceRoot' is a symlink or not a directory; refusing symlinks")
        }
        var current = workspaceRoot
        if (reportDir != workspaceRoot) {
            val reportRel = workspaceRoot.relativize(reportDir)
            for (i in 0 until reportRel.nameCount) {
                val segment = reportRel.getName(i)
                if (segment.toString().isEmpty()) continue
                current = current.resolve(segment)
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attrs.isSymbolicLink) {
                    throw ArchiveCaptureRefusal("report path '$current' is a symlink; refusing for safety")
                }
                if (!attrs.isDirectory) {
                    throw ArchiveCaptureRefusal("report path '$current' is not a directory")
                }
            }
        }
        val sourceRel = reportDir.relativize(source)
        val parentRel = sourceRel.parent
        if (parentRel != null) {
            for (i in 0 until parentRel.nameCount) {
                val segment = parentRel.getName(i)
                if (segment.toString().isEmpty()) continue
                current = current.resolve(segment)
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attrs.isSymbolicLink) {
                    throw ArchiveCaptureRefusal("report path '$current' is a symlink; refusing for safety")
                }
                if (!attrs.isDirectory) {
                    throw ArchiveCaptureRefusal("report path '$current' is not a directory")
                }
            }
        }
        val leafAttrs = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (leafAttrs.isSymbolicLink) {
            throw ArchiveCaptureRefusal("report source '$source' is a symlink; refusing for safety")
        }
        if (!leafAttrs.isRegularFile) {
            throw ArchiveCaptureRefusal("report source '$source' is not a regular file")
        }
        val currentReportReal = reportDir.toRealPath()
        if (currentReportReal != reportDirReal || !currentReportReal.startsWith(workspaceRootReal)) {
            throw ArchiveCaptureRefusal(
                "reportDir '$reportDir' resolves to '$currentReportReal' outside workspace '$workspaceRootReal'",
            )
        }
        val currentSourceReal = source.toRealPath()
        if (!currentSourceReal.startsWith(reportDirReal) || !currentSourceReal.startsWith(workspaceRootReal)) {
            throw ArchiveCaptureRefusal(
                "report source '$source' resolves to '$currentSourceReal' outside reportDir '$reportDirReal'",
            )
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
