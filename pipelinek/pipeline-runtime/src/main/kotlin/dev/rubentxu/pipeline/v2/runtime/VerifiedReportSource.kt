package dev.rubentxu.pipeline.v2.runtime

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

/**
 * The verified opening of one report source: the root and the relative path
 * in, a scoped channel out.
 *
 * The request and the granted capability stay separate. The caller names the
 * workspace root, the report directory and the source it wants read; this
 * object confirms the identity and the scope of that source — no symbolic
 * link on the way, no escape from the report directory by real path — before
 * any byte is handed over, and the granted channel stays anchored to the
 * directory it was opened from for as long as the copy lasts. A link or a
 * concurrent substitution therefore never becomes a read outside the
 * directory: the refusal stands where the opening was asked for, and no
 * stream survives it.
 *
 * When the filesystem exposes a secure directory stream the source is
 * reached by descending anchored directory streams with no-follow opens, so
 * the check and the opening are one act. Where it does not, the portable
 * fallback verifies containment with no-follow attribute reads both before
 * and after opening, and fails closed on any doubt.
 */
internal object VerifiedReportSource {

    /** One source to open: the trusted root, the report directory under it, and the file within. */
    data class Request(
        val workspaceRoot: Path,
        val reportDir: Path,
        val source: Path,
        val workspaceRootReal: Path,
        val reportDirReal: Path,
        val allowSecureDirectoryStream: Boolean,
        val customOpen: ((Path) -> InputStream)?,
    )

    /** The granted capability: the open stream, and whether a directory descriptor anchors it. */
    data class OpenedSource(
        val stream: InputStream,
        val anchoredByDescriptor: Boolean,
    )

    /**
     * Opens [Request.source] only after its containment is confirmed, or
     * refuses with [ArchiveCaptureRefusal] and grants nothing.
     *
     * A caller-supplied [Request.customOpen] is still verified before and
     * after it runs: a substitution that lands while it opens is caught by
     * the second verification, the stream it returned is closed, and the
     * refusal replaces whatever it produced.
     */
    fun open(request: Request): OpenedSource {
        val workspaceRoot = request.workspaceRoot
        val reportDir = request.reportDir
        val source = request.source
        val workspaceRootReal = request.workspaceRootReal
        val reportDirReal = request.reportDirReal
        val customOpen = request.customOpen
        if (customOpen != null) {
            verifyContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
            val stream = customOpen(source)
            try {
                verifyContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
            } catch (e: Exception) {
                suppressCleanupFailure(e) { stream.close() }
                throw e
            }
            return OpenedSource(stream = stream, anchoredByDescriptor = false)
        }
        if (request.allowSecureDirectoryStream) {
            openWithSecureDirectoryStream(workspaceRoot, reportDir, source)?.let { stream ->
                return OpenedSource(stream = stream, anchoredByDescriptor = true)
            }
        }
        // Portable fail-closed fallback when the filesystem does not expose SecureDirectoryStream:
        // verify every segment and real-path containment both before and after opening with NOFOLLOW_LINKS.
        verifyContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
        val stream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)
        try {
            verifyContained(workspaceRoot, reportDir, source, workspaceRootReal, reportDirReal)
        } catch (e: Exception) {
            suppressCleanupFailure(e) { stream.close() }
            throw e
        }
        return OpenedSource(stream = stream, anchoredByDescriptor = false)
    }

    /**
     * Confirms [Request.source] is still contained exactly as [open] required,
     * for a caller that kept a non-anchored stream and must re-check after use.
     */
    fun requireContained(request: Request) {
        verifyContained(
            request.workspaceRoot,
            request.reportDir,
            request.source,
            request.workspaceRootReal,
            request.reportDirReal,
        )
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

    private fun verifyContained(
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
}
