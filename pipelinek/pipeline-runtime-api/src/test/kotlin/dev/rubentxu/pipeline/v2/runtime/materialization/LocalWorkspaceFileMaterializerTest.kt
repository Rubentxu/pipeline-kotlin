package dev.rubentxu.pipeline.v2.runtime.materialization

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.step.artifact.AuthorizedFileDescriptor
import dev.rubentxu.pipeline.v2.domain.step.artifact.CollisionPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.ExecutablePermissionPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationError
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationOutcome
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationRequest
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LocalWorkspaceFileMaterializerTest {

    @TempDir
    lateinit var tempDir: Path

    private val materializer = LocalWorkspaceFileMaterializer()

    private fun newLocation(
        workspace: Path = tempDir.resolve("workspace"),
        cwd: Path = workspace,
    ): ExecutionLocation {
        Files.createDirectories(workspace)
        Files.createDirectories(cwd)
        return ExecutionLocation(
            workspace = WorkspaceLease.Managed(workspace),
            cwd = cwd,
        )
    }

    private fun createSourceFile(name: String, content: ByteArray, executable: Boolean = false): Path {
        val srcDir = tempDir.resolve("sources")
        Files.createDirectories(srcDir)
        val file = srcDir.resolve(name)
        Files.createDirectories(file.parent)
        Files.write(file, content)
        if (executable) {
            Files.getFileAttributeView(file, PosixFileAttributeView::class.java)
                ?.setPermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return file
    }

    private fun descriptorFor(
        source: Path,
        relativeDestination: String,
        content: ByteArray = Files.readAllBytes(source),
        executable: Boolean = false,
    ) = AuthorizedFileDescriptor(
        sourcePath = source,
        relativeDestination = relativeDestination,
        expectedSizeBytes = content.size.toLong(),
        expectedSha256 = Sha256.ofBytes(content),
        executable = executable,
    )

    private fun assertNoTempArtifacts(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            val leftovers = stream.filter {
                val name = it.fileName?.toString().orEmpty()
                name.startsWith(".pipelinek-stage-") || name.startsWith(".pipelinek-bak-")
            }.toList()
            assertTrue(leftovers.isEmpty(), "expected no staging/backup leftovers, found $leftovers")
        }
    }

    @Test
    fun `materializes multiple files into dir-scoped execution location`() {
        val ws = tempDir.resolve("ws")
        val subDir = ws.resolve("modules/app")
        val location = newLocation(ws, subDir)
        val bytesA = "alpha-bytes".toByteArray()
        val bytesB = "beta-bytes".toByteArray()
        val srcA = createSourceFile("a.txt", bytesA)
        val srcB = createSourceFile("b.bin", bytesB)

        val outcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(srcA, "out/a.txt", bytesA),
                    descriptorFor(srcB, "nested/b.bin", bytesB),
                ),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Materialized, "got $outcome")
        val files = (outcome as MaterializationOutcome.Materialized).files
        assertEquals(2, files.size)
        assertEquals("alpha-bytes", Files.readString(subDir.resolve("out/a.txt")))
        assertEquals("beta-bytes", Files.readString(subDir.resolve("nested/b.bin")))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `rejects sha256 mismatch and leaves prior destination intact`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val dest = ws.resolve("config.json")
        Files.writeString(dest, "prior-valid-content")

        val actualBytes = "corrupt-bytes".toByteArray()
        val expectedBytes = "trusted-bytes".toByteArray()
        val src = createSourceFile("corrupt.json", actualBytes)

        val outcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    AuthorizedFileDescriptor(
                        sourcePath = src,
                        relativeDestination = "config.json",
                        expectedSizeBytes = expectedBytes.size.toLong(),
                        expectedSha256 = Sha256.ofBytes(expectedBytes),
                    ),
                ),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed)
        assertTrue((outcome as MaterializationOutcome.Failed).error is MaterializationError.ChecksumMismatch)
        assertEquals("prior-valid-content", Files.readString(dest))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `rejects size mismatch and leaves no partial file`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val actualBytes = "short".toByteArray()
        val src = createSourceFile("short.bin", actualBytes)

        val outcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    AuthorizedFileDescriptor(
                        sourcePath = src,
                        relativeDestination = "out/short.bin",
                        expectedSizeBytes = 999L,
                        expectedSha256 = Sha256.ofBytes(actualBytes),
                    ),
                ),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed)
        assertTrue((outcome as MaterializationOutcome.Failed).error is MaterializationError.SizeMismatch)
        assertFalse(Files.exists(ws.resolve("out/short.bin")))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `enforces reject and overwrite collision policies and refuses directory collision`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val dest = ws.resolve("app.txt")
        Files.writeString(dest, "original")
        val newBytes = "updated".toByteArray()
        val src = createSourceFile("app.txt", newBytes)

        val rejected = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "app.txt", newBytes)),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.REJECT),
            ),
        )
        assertTrue(rejected is MaterializationOutcome.Failed)
        assertTrue((rejected as MaterializationOutcome.Failed).error is MaterializationError.DestinationCollision)
        assertEquals("original", Files.readString(dest))

        val overwritten = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "app.txt", newBytes)),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )
        assertTrue(overwritten is MaterializationOutcome.Materialized)
        assertEquals("updated", Files.readString(dest))

        val dirTarget = ws.resolve("existing-dir")
        Files.createDirectories(dirTarget)
        Files.writeString(dirTarget.resolve("keep.txt"), "keep")
        val dirCollision = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "existing-dir", newBytes)),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )
        assertTrue(dirCollision is MaterializationOutcome.Failed)
        assertTrue(
            (dirCollision as MaterializationOutcome.Failed).error is MaterializationError.DestinationIsDirectory,
        )
        assertEquals("keep", Files.readString(dirTarget.resolve("keep.txt")))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `simulated disk-full during staging leaves prior destination intact and cleans temp files`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val dest = ws.resolve("artifact.jar")
        Files.writeString(dest, "intact-prior")

        val bytes = "new-artifact-content".toByteArray()
        val src = createSourceFile("artifact.jar", bytes)

        val failingMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { _, stagingFile ->
                Files.write(stagingFile, "partial-".toByteArray())
                throw IOException("No space left on device")
            },
            fileMover = { s, d -> Files.move(s, d) },
        )

        val outcome = failingMaterializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "artifact.jar", bytes)),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed)
        assertTrue((outcome as MaterializationOutcome.Failed).error is MaterializationError.IoFailure)
        assertEquals("intact-prior", Files.readString(dest))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `rolls back committed files when a later file fails during batch commit`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val firstDest = ws.resolve("first.txt")
        Files.writeString(firstDest, "first-before")

        val bytes1 = "first-after".toByteArray()
        val bytes2 = "second-after".toByteArray()
        val src1 = createSourceFile("first.txt", bytes1)
        val src2 = createSourceFile("second.txt", bytes2)

        val moveCalls = AtomicInteger(0)
        val failingCommitMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { s, d -> Files.write(d, Files.readAllBytes(s)) },
            fileMover = { s, d ->
                // Call 1 moves first.txt -> backup, call 2 moves staged1 -> first.txt, call 3 fails on second.txt
                if (moveCalls.incrementAndGet() == 3) {
                    throw IOException("Simulated I/O error on second file commit")
                }
                Files.move(s, d, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            },
        )

        val outcome = failingCommitMaterializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(src1, "first.txt", bytes1),
                    descriptorFor(src2, "second.txt", bytes2),
                ),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed)
        assertTrue((outcome as MaterializationOutcome.Failed).error is MaterializationError.IoFailure)
        assertEquals("first-before", Files.readString(firstDest))
        assertFalse(Files.exists(ws.resolve("second.txt")))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `rejects symlinks in source destination and parent directories`() {
        val ws = tempDir.resolve("ws")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val location = newLocation(ws)

        val realSecret = outside.resolve("secret.txt")
        val secretBytes = "secret".toByteArray()
        Files.write(realSecret, secretBytes)

        // 1. Source is a symlink
        val symSource = tempDir.resolve("sym-source.txt")
        Files.createSymbolicLink(symSource, realSecret)
        val srcOutcome = materializer.materialize(
            MaterializationRequest(location, listOf(descriptorFor(symSource, "out.txt", secretBytes))),
        )
        assertTrue(srcOutcome is MaterializationOutcome.Failed)
        assertTrue((srcOutcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected)

        // 2. Destination parent directory is a symlink escaping workspace
        val validBytes = "ok".toByteArray()
        val validSrc = createSourceFile("ok.txt", validBytes)
        Files.createSymbolicLink(ws.resolve("escape-dir"), outside)
        val parentSymOutcome = materializer.materialize(
            MaterializationRequest(location, listOf(descriptorFor(validSrc, "escape-dir/out.txt", validBytes))),
        )
        assertTrue(parentSymOutcome is MaterializationOutcome.Failed)
        assertTrue((parentSymOutcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected)
        assertFalse(Files.exists(outside.resolve("out.txt")))

        // 3. Destination itself is a symlink
        Files.createSymbolicLink(ws.resolve("sym-dest.txt"), outside.resolve("target.txt"))
        val destSymOutcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(validSrc, "sym-dest.txt", validBytes)),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )
        assertTrue(destSymOutcome is MaterializationOutcome.Failed)
        assertTrue((destSymOutcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected)
        assertFalse(Files.exists(outside.resolve("target.txt")))

        // 4. Destination parent directory is an in-workspace symlink (redirects writes inside workspace)
        val realSub = ws.resolve("real-sub")
        Files.createDirectories(realSub)
        Files.createSymbolicLink(ws.resolve("in-ws-link"), realSub)
        val inWsSymOutcome = materializer.materialize(
            MaterializationRequest(location, listOf(descriptorFor(validSrc, "in-ws-link/out.txt", validBytes))),
        )
        assertTrue(inWsSymOutcome is MaterializationOutcome.Failed)
        assertTrue((inWsSymOutcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected)
        assertFalse(Files.exists(realSub.resolve("out.txt")))
    }

    @Test
    fun `rejects hardlinks in source and existing destination`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val bytes = "hardlinked".toByteArray()
        val src = createSourceFile("hard.bin", bytes)
        val extraLink = tempDir.resolve("extra-hardlink.bin")
        Files.createLink(extraLink, src)

        val srcOutcome = materializer.materialize(
            MaterializationRequest(location, listOf(descriptorFor(src, "hard.bin", bytes))),
        )
        assertTrue(srcOutcome is MaterializationOutcome.Failed)
        assertTrue((srcOutcome as MaterializationOutcome.Failed).error is MaterializationError.HardlinkRejected)

        // Existing destination with hardlink under OVERWRITE
        val cleanBytes = "clean".toByteArray()
        val cleanSrc = createSourceFile("clean.bin", cleanBytes)
        val dest = ws.resolve("linked-dest.bin")
        Files.writeString(dest, "existing")
        Files.createLink(tempDir.resolve("dest-other-link.bin"), dest)

        val destOutcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(cleanSrc, "linked-dest.bin", cleanBytes)),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )
        assertTrue(destOutcome is MaterializationOutcome.Failed)
        assertTrue((destOutcome as MaterializationOutcome.Failed).error is MaterializationError.HardlinkRejected)
    }

    @Test
    fun `allows workspace reached through a symlinked ancestor`() {
        val realParent = tempDir.resolve("real-parent")
        Files.createDirectories(realParent)
        val linkParent = tempDir.resolve("link-parent")
        Files.createSymbolicLink(linkParent, realParent)

        val wsViaLink = linkParent.resolve("ws")
        val location = newLocation(wsViaLink)
        val bytes = "hello".toByteArray()
        val src = createSourceFile("hello.txt", bytes)

        val outcome = materializer.materialize(
            MaterializationRequest(location, listOf(descriptorFor(src, "dir/hello.txt", bytes))),
        )

        assertTrue(outcome is MaterializationOutcome.Materialized, "got $outcome")
        assertEquals("hello", Files.readString(realParent.resolve("ws/dir/hello.txt")))
    }

    @Test
    fun `applies executable permission only when authorized by both descriptor and policy`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val bytes = "#!/bin/sh\necho ok\n".toByteArray()
        // Source has +x on disk, but descriptor defaults to executable = false.
        val src = createSourceFile("script.sh", bytes, executable = true)

        val defaultOutcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "non-exec.sh", bytes, executable = false)),
                policy = MaterializationPolicy(executablePolicy = ExecutablePermissionPolicy.ALLOW_AUTHORIZED),
            ),
        )
        assertTrue(defaultOutcome is MaterializationOutcome.Materialized)
        assertFalse(Files.isExecutable(ws.resolve("non-exec.sh")))

        val forbiddenOutcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "forbidden.sh", bytes, executable = true)),
                policy = MaterializationPolicy(executablePolicy = ExecutablePermissionPolicy.FORBID),
            ),
        )
        assertTrue(forbiddenOutcome is MaterializationOutcome.Failed)
        assertTrue(
            (forbiddenOutcome as MaterializationOutcome.Failed).error is MaterializationError.ExecutableNotAuthorized,
        )
        assertFalse(Files.exists(ws.resolve("forbidden.sh")))

        val authorizedOutcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(descriptorFor(src, "run.sh", bytes, executable = true)),
                policy = MaterializationPolicy(executablePolicy = ExecutablePermissionPolicy.ALLOW_AUTHORIZED),
            ),
        )
        assertTrue(authorizedOutcome is MaterializationOutcome.Materialized)
        assertTrue(Files.isExecutable(ws.resolve("run.sh")))
        val materialized = (authorizedOutcome as MaterializationOutcome.Materialized).files.single()
        assertTrue(materialized.executable)
    }

    @Test
    fun `rejects traversal and absolute destination paths end to end`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val bytes = "data".toByteArray()
        val src = createSourceFile("data.txt", bytes)

        for (badDest in listOf("../escape.txt", "/etc/passwd", ws.resolve("abs.txt").toString())) {
            val outcome = materializer.materialize(
                MaterializationRequest(location, listOf(descriptorFor(src, badDest, bytes))),
            )
            assertTrue(outcome is MaterializationOutcome.Failed, "expected failure for '$badDest'")
        }
    }

    @Test
    fun `refuses a destination parent replaced by a symlink between entries of the same batch`() {
        val ws = tempDir.resolve("ws")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val location = newLocation(ws)
        // The second entry's parent is a real empty directory when the preflight
        // judges it; staging the first entry replaces it with a link out of the
        // workspace. The refusal must happen before anything is written through
        // the link, and the already staged first entry must not be committed.
        Files.createDirectories(ws.resolve("b"))
        val bytes1 = "first-bytes".toByteArray()
        val bytes2 = "second-bytes".toByteArray()
        val src1 = createSourceFile("first.txt", bytes1)
        val src2 = createSourceFile("second.txt", bytes2)

        val copyCalls = AtomicInteger(0)
        val swappingMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { source, stagingFile ->
                copyCalls.incrementAndGet()
                Files.write(stagingFile, Files.readAllBytes(source))
                if (source == src1) {
                    Files.delete(ws.resolve("b"))
                    Files.createSymbolicLink(ws.resolve("b"), outside)
                }
            },
            fileMover = { s, d -> Files.move(s, d, StandardCopyOption.REPLACE_EXISTING) },
        )

        val outcome = swappingMaterializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(src1, "a/first.txt", bytes1),
                    descriptorFor(src2, "b/second.txt", bytes2),
                ),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed, "got $outcome")
        assertTrue(
            (outcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected,
            "got ${outcome.error}",
        )
        assertFalse(Files.exists(outside.resolve("second.txt")), "no byte may land outside the workspace")
        assertFalse(Files.exists(ws.resolve("a/first.txt")), "a refused batch commits nothing")
        assertEquals(
            1,
            copyCalls.get(),
            "the second entry must be refused before its staging copy is written",
        )
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `refuses the commit when the destination parent is replaced by a symlink during staging`() {
        val ws = tempDir.resolve("ws")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val location = newLocation(ws)
        Files.createDirectories(ws.resolve("sub"))
        val bytes = "payload-bytes".toByteArray()
        val src = createSourceFile("file.txt", bytes)

        val swappingMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { source, stagingFile ->
                Files.write(stagingFile, Files.readAllBytes(source))
                // The staging file already sits inside sub/; moving sub/ aside and
                // linking its name outside leaves the staged path pointing through
                // the link. The same-named file is also planted outside, so the
                // staging verification that reads through the link still passes:
                // only a fresh judgement at commit time can refuse this swap.
                val stagingName = stagingFile.fileName.toString()
                Files.move(ws.resolve("sub"), ws.resolve("sub-moved"))
                Files.createSymbolicLink(ws.resolve("sub"), outside)
                Files.write(
                    outside.resolve(stagingName),
                    Files.readAllBytes(ws.resolve("sub-moved").resolve(stagingName)),
                )
            },
            fileMover = { s, d -> Files.move(s, d, StandardCopyOption.REPLACE_EXISTING) },
        )

        val outcome = swappingMaterializer.materialize(
            MaterializationRequest(location = location, files = listOf(descriptorFor(src, "sub/file.txt", bytes))),
        )

        assertTrue(outcome is MaterializationOutcome.Failed, "got $outcome")
        assertTrue(
            (outcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected,
            "got ${outcome.error}",
        )
        assertFalse(Files.exists(outside.resolve("file.txt")), "no byte may land outside the workspace")
    }

    @Test
    fun `preserves the private POSIX modes of the source instead of degrading them to the base`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val secretBytes = "secret".toByteArray()
        val toolBytes = "#!/bin/sh\necho ok\n".toByteArray()
        val plainBytes = "plain".toByteArray()
        val secret = createSourceFile("secret.txt", secretBytes).also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-------"))
        }
        val tool = createSourceFile("tool.sh", toolBytes).also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
        }
        val plain = createSourceFile("plain.txt", plainBytes).also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-r--r--"))
        }

        val outcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(secret, "secret.txt", secretBytes),
                    descriptorFor(tool, "tool.sh", toolBytes, executable = true),
                    descriptorFor(tool, "tool-noexec.sh", toolBytes, executable = false),
                    descriptorFor(plain, "plain.txt", plainBytes),
                ),
                policy = MaterializationPolicy(executablePolicy = ExecutablePermissionPolicy.ALLOW_AUTHORIZED),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Materialized, "got $outcome")
        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.resolve("secret.txt"))),
            "a 0600 source restores 0600, not the 0644 base",
        )
        assertEquals(
            "rwx------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.resolve("tool.sh"))),
            "a 0700 source restores 0700, not the 0755 base",
        )
        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.resolve("tool-noexec.sh"))),
            "without the authorized execute request the execute bits are stripped and the mode stays private",
        )
        assertFalse(Files.isExecutable(ws.resolve("tool-noexec.sh")))
        assertEquals(
            "rw-r--r--",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.resolve("plain.txt"))),
        )
    }

    @Test
    fun `grants the authorized execute bits when the source carried none`() {
        val ws = tempDir.resolve("ws")
        val location = newLocation(ws)
        val toolBytes = "#!/bin/sh\necho ok\n".toByteArray()
        // A remotely downloaded source arrives 0644: the missing execute bits are
        // a transport artifact, so the descriptor and the policy are the authority.
        val transported = createSourceFile("transported.sh", toolBytes).also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-r--r--"))
        }
        val faithful = createSourceFile("faithful.sh", toolBytes).also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx--x--x"))
        }

        val outcome = materializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(transported, "transported.sh", toolBytes, executable = true),
                    descriptorFor(faithful, "faithful.sh", toolBytes, executable = true),
                ),
                policy = MaterializationPolicy(executablePolicy = ExecutablePermissionPolicy.ALLOW_AUTHORIZED),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Materialized, "got $outcome")
        assertEquals(
            "rwxr-xr-x",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.resolve("transported.sh"))),
            "a 0644 source with an authorized execute request restores 0755",
        )
        assertTrue(Files.isExecutable(ws.resolve("transported.sh")))
        assertTrue((outcome as MaterializationOutcome.Materialized).files.first().executable)
        assertEquals(
            "rwx--x--x",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(ws.resolve("faithful.sh"))),
            "a 0711 source keeps its own execute pattern",
        )
    }

    @Test
    fun `keeps foreign files untouched and its own staging file accounted when the parent is swapped during staging`() {
        val ws = tempDir.resolve("ws")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val location = newLocation(ws)
        Files.createDirectories(ws.resolve("sub"))
        Files.writeString(outside.resolve("file.txt"), "foreign-sentinel")
        val bytes = "payload-bytes".toByteArray()
        val src = createSourceFile("file.txt", bytes)
        val stagingNames = CopyOnWriteArrayList<String>()

        val swappingMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { source, stagingFile ->
                Files.write(stagingFile, Files.readAllBytes(source))
                val stagingName = stagingFile.fileName.toString()
                stagingNames.add(stagingName)
                // The parent is moved aside and its name linked outside; a
                // same-named staging file is planted outside, so a cleanup that
                // deletes by name would remove the foreign copy and leave the
                // real staging file behind in the moved directory.
                Files.move(ws.resolve("sub"), ws.resolve("sub-moved"))
                Files.createSymbolicLink(ws.resolve("sub"), outside)
                Files.writeString(outside.resolve(stagingName), "planted-foreign")
            },
            fileMover = { s, d -> Files.move(s, d, StandardCopyOption.REPLACE_EXISTING) },
        )

        val outcome = swappingMaterializer.materialize(
            MaterializationRequest(location = location, files = listOf(descriptorFor(src, "sub/file.txt", bytes))),
        )

        assertTrue(outcome is MaterializationOutcome.Failed, "got $outcome")
        assertTrue(
            (outcome as MaterializationOutcome.Failed).error is MaterializationError.SymlinkRejected,
            "got ${outcome.error}",
        )
        assertEquals("foreign-sentinel", Files.readString(outside.resolve("file.txt")))
        val stagingName = stagingNames.single()
        assertEquals(
            "planted-foreign",
            Files.readString(outside.resolve(stagingName)),
            "cleanup must not delete the foreign staging copy through the swapped parent",
        )
        assertEquals(
            "payload-bytes",
            Files.readString(ws.resolve("sub-moved").resolve(stagingName)),
            "the materializer's own staging file stays accounted in the moved directory",
        )
    }

    @Test
    fun `rollback deletes no foreign file when the parent is swapped after the first commit`() {
        val ws = tempDir.resolve("ws")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val location = newLocation(ws)
        val bytes1 = "first-new".toByteArray()
        val bytes2 = "second-new".toByteArray()
        val src1 = createSourceFile("a.txt", bytes1)
        val src2 = createSourceFile("b.txt", bytes2)
        val destA = ws.resolve("sub1/a.txt")
        val destB = ws.resolve("sub2/b.txt")

        val swappingMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { s, d -> Files.write(d, Files.readAllBytes(s)) },
            fileMover = { s, d ->
                if (d == destB) {
                    throw IOException("Simulated I/O error on second file commit")
                }
                Files.move(s, d, StandardCopyOption.REPLACE_EXISTING)
                if (d == destA) {
                    // After the first commit the parent is moved aside and linked
                    // outside, with a foreign sentinel under the committed name.
                    // A rollback that deletes by name removes the sentinel.
                    Files.move(ws.resolve("sub1"), ws.resolve("sub1-moved"))
                    Files.createSymbolicLink(ws.resolve("sub1"), outside)
                    Files.writeString(outside.resolve("a.txt"), "foreign-sentinel")
                }
            },
        )

        val outcome = swappingMaterializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(src1, "sub1/a.txt", bytes1),
                    descriptorFor(src2, "sub2/b.txt", bytes2),
                ),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed, "got $outcome")
        assertTrue(
            (outcome as MaterializationOutcome.Failed).error is MaterializationError.IoFailure,
            "got ${outcome.error}",
        )
        assertEquals(
            "foreign-sentinel",
            Files.readString(outside.resolve("a.txt")),
            "rollback must not delete the foreign file behind the swapped parent",
        )
        assertEquals(
            "first-new",
            Files.readString(ws.resolve("sub1-moved/a.txt")),
            "the committed file stays accounted in the moved directory",
        )
        assertFalse(Files.exists(destB))
        assertNoTempArtifacts(ws)
    }

    @Test
    fun `rollback restores no foreign file when the parent is swapped after an overwrite commit`() {
        val ws = tempDir.resolve("ws")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val location = newLocation(ws)
        Files.createDirectories(ws.resolve("sub1"))
        Files.writeString(ws.resolve("sub1/a.txt"), "original")
        val bytes1 = "first-new".toByteArray()
        val bytes2 = "second-new".toByteArray()
        val src1 = createSourceFile("a.txt", bytes1)
        val src2 = createSourceFile("b.txt", bytes2)
        val destA = ws.resolve("sub1/a.txt")
        val destB = ws.resolve("sub2/b.txt")
        val backupNames = CopyOnWriteArrayList<String>()

        val swappingMaterializer = LocalWorkspaceFileMaterializer(
            stagingCopier = { s, d -> Files.write(d, Files.readAllBytes(s)) },
            fileMover = { s, d ->
                if (d.fileName.toString().startsWith(".pipelinek-bak-")) {
                    backupNames.add(d.fileName.toString())
                }
                if (d == destB) {
                    throw IOException("Simulated I/O error on second file commit")
                }
                Files.move(s, d, StandardCopyOption.REPLACE_EXISTING)
                if (d == destA && s.fileName.toString().startsWith(".pipelinek-stage-")) {
                    // After the overwrite commit the parent is moved aside and
                    // linked outside; foreign files are planted under both the
                    // destination and the captured backup name. A rollback that
                    // restores by name would move the planted backup over the
                    // foreign destination.
                    Files.move(ws.resolve("sub1"), ws.resolve("sub1-moved"))
                    Files.createSymbolicLink(ws.resolve("sub1"), outside)
                    Files.writeString(outside.resolve("a.txt"), "foreign-sentinel")
                    Files.writeString(outside.resolve(backupNames.single()), "foreign-backup")
                }
            },
        )

        val outcome = swappingMaterializer.materialize(
            MaterializationRequest(
                location = location,
                files = listOf(
                    descriptorFor(src1, "sub1/a.txt", bytes1),
                    descriptorFor(src2, "sub2/b.txt", bytes2),
                ),
                policy = MaterializationPolicy(collisionPolicy = CollisionPolicy.OVERWRITE),
            ),
        )

        assertTrue(outcome is MaterializationOutcome.Failed, "got $outcome")
        assertEquals(
            "foreign-sentinel",
            Files.readString(outside.resolve("a.txt")),
            "rollback must not restore over the foreign file behind the swapped parent",
        )
        assertEquals(
            "foreign-backup",
            Files.readString(outside.resolve(backupNames.single())),
            "rollback must not move the foreign backup copy",
        )
        assertEquals(
            "first-new",
            Files.readString(ws.resolve("sub1-moved/a.txt")),
            "the committed overwrite stays accounted in the moved directory",
        )
        assertEquals(
            "original",
            Files.readString(ws.resolve("sub1-moved").resolve(backupNames.single())),
            "the real backup stays accounted in the moved directory",
        )
        assertFalse(Files.exists(destB))
    }
}
