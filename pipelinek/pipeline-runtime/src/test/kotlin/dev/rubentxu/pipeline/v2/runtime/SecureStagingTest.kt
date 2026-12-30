package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The staging law of [SecureStaging], exercised without the archive around it.
 *
 * The promises are that a regular source is sealed at its digest address with a
 * verified staged copy waiting for its visible name, that a source substituted
 * between selection and copy — a link grown at the selected name, resolving
 * outside the workspace — is refused before a byte is retained so its bytes never
 * reach a digest address, and that a failure of the verified copy after the
 * placement releases the occupied address instead of leaving it unowned.
 */
class SecureStagingTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var workspace: Path
    private lateinit var controlRoot: Path
    private lateinit var artifactDir: Path
    private lateinit var blobDir: Path
    private lateinit var layout: StagingLayout
    private lateinit var store: RetainedCaptureStore

    @BeforeEach
    fun setUp() {
        workspace = Files.createDirectories(tempDir.resolve("workspace"))
        controlRoot = tempDir.resolve("control")
        artifactDir = Files.createDirectories(controlRoot.resolve("artefacts/run-1/stage-a"))
        blobDir = artifactDir.resolve(BLOB_ZONE)
        val retentionRoot = artifactDir.parent.parent.toRealPath()
        layout = StagingLayout(workspace, workspace.toRealPath(), artifactDir, blobDir, retentionRoot)
        store = RetainedCaptureStore(controlRoot)
    }

    private fun realStaging() = SecureStaging("run-1", "stage-a") { source, dest, expected, relativePath ->
        SecureStaging.copyVerified(source, dest, expected, relativePath)
    }

    @Test
    fun `a regular source is sealed at its digest address with a verified staged copy`() {
        val content = "captured-bytes"
        val source = Files.writeString(workspace.resolve("a.txt"), content)

        val prepared = realStaging().prepareOne(store, source, layout, null, 0L)

        val sha = Sha256.ofText(content)
        assertEquals("a.txt", prepared.name)
        assertEquals(content.length.toLong(), prepared.size)
        assertEquals(sha, prepared.sha256)
        assertEquals("run-1", prepared.runId)
        assertEquals("stage-a", prepared.stageName)
        assertEquals(content, Files.readString(blobDir.resolve(sha)), "the digest address holds the sealed bytes")
        assertEquals(content, Files.readString(prepared.stagedVisible), "the staged visible copy is verified")
        assertEquals(blobDir.resolve(sha), prepared.occupiedBlob, "this attempt occupied the address")
        assertEquals(artifactDir.resolve("a.txt"), prepared.visibleTarget)
        assertTrue(Files.notExists(prepared.visibleTarget), "staging never publishes the visible name")
        assertEquals(
            setOf(sha),
            Files.list(blobDir).use { stream -> stream.map { it.fileName.toString() }.toList().toSet() },
            "no staging copy stays behind in the zone",
        )
    }

    @Test
    fun `a source substituted to leave the workspace between selection and copy is never sealed`() {
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        val secret = Files.writeString(outside.resolve("secret.txt"), "outside-bytes")
        // Selection produced this name when it still named a workspace file; by the
        // time staging resolves it, a link grown there points outside.
        val selected = workspace.resolve("escape.txt")
        Files.createSymbolicLink(selected, secret.toAbsolutePath())

        val failure = assertThrows(ArchiveCaptureRefusal::class.java) {
            realStaging().prepareOne(store, selected, layout, null, 0L)
        }

        val message = requireNotNull(failure.message)
        assertTrue(message.contains("resolves outside the workspace root"), message)
        assertTrue(
            Files.notExists(blobDir.resolve(Sha256.ofText("outside-bytes"))),
            "the substituted source's bytes never reach a digest address",
        )
    }

    @Test
    fun `a verified copy that fails after the placement releases the occupied address`() {
        val content = "captured-content"
        val source = Files.writeString(workspace.resolve("a.txt"), content)
        val sha = Sha256.ofText(content)
        val failing = SecureStaging("run-1", "stage-a") { _, _, _, _ ->
            throw IOException("the staging copy failed after the placement")
        }

        val failure = assertThrows(IOException::class.java) {
            failing.prepareOne(store, source, layout, null, 0L)
        }

        val message = requireNotNull(failure.message)
        assertTrue(message.contains("the staging copy failed"), message)
        assertTrue(
            Files.notExists(blobDir.resolve(sha)),
            "the occupied address goes back instead of staying behind unowned",
        )
        val leftovers = Files.list(artifactDir).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.startsWith(".staged-") }.toList()
        }
        assertEquals(emptyList<String>(), leftovers, "the staged visible copy is taken back")
    }

    @Test
    fun `identical content shares the held address instead of occupying it again`() {
        val content = "shared-bytes"
        val first = Files.writeString(workspace.resolve("a.txt"), content)
        val second = Files.writeString(workspace.resolve("b.txt"), content)
        val staging = realStaging()

        val preparedFirst = staging.prepareOne(store, first, layout, null, 0L)
        val preparedSecond = staging.prepareOne(store, second, layout, null, content.length.toLong())

        assertEquals(blobDir.resolve(preparedFirst.sha256), preparedFirst.occupiedBlob)
        assertNull(preparedSecond.occupiedBlob, "an address already held is shared, never re-occupied")
        assertEquals(content, Files.readString(preparedSecond.stagedVisible))
        assertEquals(
            content,
            Files.readString(blobDir.resolve(preparedSecond.sha256)),
            "the shared address still holds the bytes",
        )
    }
}
