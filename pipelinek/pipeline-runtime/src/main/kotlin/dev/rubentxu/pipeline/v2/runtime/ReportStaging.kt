package dev.rubentxu.pipeline.v2.runtime

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Stages the selected files in order, discarding the snapshot on any failure.
 * Selection sizes can go stale, so the copy charges actual bytes and reads at
 * most one byte beyond the remaining budget to distinguish EOF from overflow.
 */
internal class ReportStaging(
    private val limits: PublishHtmlLimits,
    private val allowSecureDirectoryStream: Boolean,
    private val openSource: ((Path) -> InputStream)?,
    private val resolveWorkspaceRoot: () -> Path,
) {
    fun stage(root: Path, matched: List<Path>, staging: Path): List<Path> {
        return try {
            stageFiles(root, matched, staging)
        } catch (e: Exception) {
            suppressCleanupFailure(e) { ReportCleanup.deleteTree(staging) }
            throw e
        }
    }

    private fun stageFiles(root: Path, matched: List<Path>, staging: Path): List<Path> {
        if (matched.size > limits.maxFiles) throw ArchiveCaptureRefusal("report exceeds the file limit")
        val workspaceRoot = resolveWorkspaceRoot().normalize()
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
            val verifiedRequest = VerifiedReportSource.Request(
                workspaceRoot = workspaceRoot,
                reportDir = normalizedReportDir,
                source = normalizedSource,
                workspaceRootReal = workspaceRootReal,
                reportDirReal = reportDirReal,
                allowSecureDirectoryStream = allowSecureDirectoryStream,
                customOpen = openSource,
            )
            val opened = VerifiedReportSource.open(verifiedRequest)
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
                VerifiedReportSource.requireContained(verifiedRequest)
            }
            target
        }
    }
}
