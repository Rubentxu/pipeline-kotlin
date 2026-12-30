package dev.rubentxu.pipeline.v2.runtime

import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * The verified opening at its own seam.
 *
 * The claim under trial: a contained regular file opens and yields its
 * bytes, while every escape is refused before anything is granted — a
 * symbolic link at the leaf, a symbolic link standing in for an ancestor
 * directory, a source that is not a regular file, and a substitution that
 * lands while a caller-supplied opening runs. The refusal grants no stream,
 * and the substituted opening leaves no stream open behind it.
 */
class VerifiedReportSourceTest {

    @TempDir
    lateinit var tempDir: Path

    private fun workspace(): Path = Files.createDirectories(tempDir.resolve("workspace"))

    private fun reportDir(workspace: Path, name: String = "report"): Path =
        Files.createDirectories(workspace.resolve(name))

    private fun request(
        workspace: Path,
        reportDir: Path,
        source: Path,
        allowSecureDirectoryStream: Boolean = true,
        customOpen: ((Path) -> InputStream)? = null,
    ): VerifiedReportSource.Request = VerifiedReportSource.Request(
        workspaceRoot = workspace,
        reportDir = reportDir,
        source = source,
        workspaceRootReal = workspace.toRealPath(),
        reportDirReal = reportDir.toRealPath(),
        allowSecureDirectoryStream = allowSecureDirectoryStream,
        customOpen = customOpen,
    )

    private fun write(path: Path, bytes: ByteArray): Path {
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
        return path
    }

    private class TrackingStream(delegate: InputStream) : FilterInputStream(delegate) {
        var closed: Boolean = false
        override fun close() {
            closed = true
            super.close()
        }
    }

    @Test
    fun `a contained nested source opens and yields its bytes through the secure stream`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val source = write(report.resolve("a/b/index.html"), "inside".toByteArray())

        val opened = VerifiedReportSource.open(request(workspace, report, source))

        opened.stream.use { assertArrayEquals("inside".toByteArray(), it.readBytes()) }
    }

    @Test
    fun `a contained nested source opens unanchored through the portable fallback`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val source = write(report.resolve("a/b/index.html"), "inside".toByteArray())

        val opened = VerifiedReportSource.open(
            request(workspace, report, source, allowSecureDirectoryStream = false),
        )

        assertFalse(opened.anchoredByDescriptor)
        opened.stream.use { assertArrayEquals("inside".toByteArray(), it.readBytes()) }
    }

    @Test
    fun `a caller supplied opening of a contained source is granted unanchored`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val source = write(report.resolve("index.html"), "inside".toByteArray())

        val opened = VerifiedReportSource.open(
            request(workspace, report, source, customOpen = { Files.newInputStream(it) }),
        )

        assertFalse(opened.anchoredByDescriptor)
        opened.stream.use { assertArrayEquals("inside".toByteArray(), it.readBytes()) }
    }

    @Test
    fun `a leaf symlink is refused on both openings and grants nothing`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val target = write(workspace.resolve("elsewhere.html"), "outside".toByteArray())
        val source = report.resolve("index.html")
        Files.createSymbolicLink(source, target)

        val secure = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.open(request(workspace, report, source))
        }
        val fallback = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.open(request(workspace, report, source, allowSecureDirectoryStream = false))
        }
        assertTrue(secure.message.orEmpty().contains("symlink"), secure.message)
        assertTrue(fallback.message.orEmpty().contains("symlink"), fallback.message)
    }

    @Test
    fun `an ancestor symlink to outside is refused on both openings`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val external = Files.createDirectories(tempDir.resolve("external"))
        write(external.resolve("index.html"), "outside".toByteArray())
        Files.createSymbolicLink(report.resolve("sub"), external)
        val source = report.resolve("sub/index.html")

        val secure = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.open(request(workspace, report, source))
        }
        val fallback = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.open(request(workspace, report, source, allowSecureDirectoryStream = false))
        }
        assertTrue(secure.message.orEmpty().contains("symlink"), secure.message)
        assertTrue(fallback.message.orEmpty().contains("symlink"), fallback.message)
    }

    @Test
    fun `a substitution landing during a caller supplied opening is refused and leaves no stream open`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val source = write(report.resolve("sub/index.html"), "inside".toByteArray())
        val external = Files.createDirectories(tempDir.resolve("external"))
        write(external.resolve("index.html"), "outside".toByteArray())
        var granted: TrackingStream? = null

        val refusal = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.open(
                request(
                    workspace,
                    report,
                    source,
                    customOpen = { path ->
                        Files.move(report.resolve("sub"), report.resolve("old-sub"))
                        Files.createSymbolicLink(report.resolve("sub"), external)
                        TrackingStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)).also { granted = it }
                    },
                ),
            )
        }

        assertTrue(refusal.message.orEmpty().contains("symlink"), refusal.message)
        assertTrue(granted?.closed == true, "the substituted opening must not leave its stream open")
    }

    @Test
    fun `a source that is not a regular file is refused`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val source = Files.createDirectories(report.resolve("dir.html"))

        val refusal = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.open(request(workspace, report, source, allowSecureDirectoryStream = false))
        }
        assertTrue(refusal.message.orEmpty().contains("not a regular file"), refusal.message)
    }

    @Test
    fun `containment re-verification passes a contained source and refuses a linked one`() {
        val workspace = workspace()
        val report = reportDir(workspace)
        val good = write(report.resolve("index.html"), "inside".toByteArray())
        val target = write(workspace.resolve("elsewhere.html"), "outside".toByteArray())
        val linked = report.resolve("linked.html")
        Files.createSymbolicLink(linked, target)

        assertDoesNotThrow { VerifiedReportSource.requireContained(request(workspace, report, good)) }
        val refusal = assertThrows<ArchiveCaptureRefusal> {
            VerifiedReportSource.requireContained(request(workspace, report, linked))
        }
        assertTrue(refusal.message.orEmpty().contains("symlink"), refusal.message)
    }
}
