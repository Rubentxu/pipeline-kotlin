package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The read-back law of [ReceiptReader], exercised without the archive around it.
 *
 * The promises are that the real reader hands out exactly the bytes the receipt
 * names from the digest address, that a stale receipt — a size the address does
 * not hold, same-size foreign bytes, an address holding nothing, a link planted
 * at the address — is refused instead of delivering bytes it cannot vouch for,
 * and that an opening which fails, or delivers bytes digesting to another
 * identity, answers with a typed refusal beside the effect.
 */
class ReceiptReaderTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var controlRoot: Path
    private lateinit var blobDir: Path

    @BeforeEach
    fun setUp() {
        controlRoot = tempDir.resolve("control")
        val artifactDir = Files.createDirectories(controlRoot.resolve("artefacts/run-1/stage-a"))
        blobDir = Files.createDirectories(artifactDir.resolve(BLOB_ZONE))
    }

    private fun realReader() = ReceiptReader(controlRoot) { blob, expectedSize ->
        ReceiptReader.readStoredBytesOnce(blob, expectedSize)
    }

    private fun receiptFor(content: String, size: Long = content.length.toLong()): CaptureReceipt =
        CaptureReceipt(
            captureId = ArtifactId.mint(),
            runId = "run-1",
            stageName = "stage-a",
            name = ArtifactName("build/a.txt"),
            blobId = BlobId(Sha256.ofText(content)),
            size = size,
        )

    private fun planted(receipt: CaptureReceipt, content: String): Path =
        Files.writeString(blobDir.resolve(receipt.blobId.value), content)

    @Test
    fun `the real reader returns the bytes the receipt names`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        planted(receipt, content)

        val read = realReader().openCapture(receipt)

        val bytes = assertInstanceOf(CapturedBytes::class.java, read)
        assertEquals(content, String(bytes.bytes, Charsets.UTF_8))
    }

    @Test
    fun `a stale receipt naming a size the address does not hold refuses instead of delivering foreign bytes`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        planted(receipt, content)

        val read = realReader().openCapture(receipt.copy(size = receipt.size + 1))

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(refusal.message.contains((receipt.size + 1).toString()), refusal.message)
        assertTrue(refusal.message.contains(receipt.size.toString()), refusal.message)
    }

    @Test
    fun `an address holding same-size foreign bytes refuses on the digest instead of delivering them`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        planted(receipt, "z".repeat(content.length))

        val read = realReader().openCapture(receipt)

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(refusal.message.contains("digesting to"), refusal.message)
        assertTrue(refusal.message.contains(receipt.blobId.value), refusal.message)
    }

    @Test
    fun `an address holding no capture refuses the read-back`() {
        val receipt = receiptFor("captured-content")

        val read = realReader().openCapture(receipt)

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(refusal.message.contains(receipt.name.value), refusal.message)
        assertTrue(refusal.message.contains("holds no capture"), refusal.message)
    }

    @Test
    fun `a link planted at the digest address refuses the read-back instead of being followed`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        val twin = Files.writeString(tempDir.resolve("twin-target"), content)
        Files.createSymbolicLink(blobDir.resolve(receipt.blobId.value), twin.toAbsolutePath())

        val read = realReader().openCapture(receipt)

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(refusal.message.contains("not a regular stored file"), refusal.message)
    }

    @Test
    fun `a receipt naming more than the read-back ceiling is refused rather than read`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        planted(receipt, content)

        val read = realReader().openCapture(
            receipt.copy(size = ArchiveArtifactsOperations.MAX_READ_BACK_BYTES + 1),
        )

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(
            refusal.message.contains(ArchiveArtifactsOperations.MAX_READ_BACK_BYTES.toString()),
            refusal.message,
        )
    }

    @Test
    fun `an opening that fails answers with a refusal beside the effect, never with bytes`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        planted(receipt, content)
        val failing = ReceiptReader(controlRoot) { _, _ ->
            throw IOException("the opening failed")
        }

        val read = failing.openCapture(receipt)

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(refusal.message.contains("could not be read back"), refusal.message)
        assertTrue(refusal.message.contains("the opening failed"), refusal.message)
    }

    @Test
    fun `bytes the opening delivers that digest to another identity are refused, never handed out`() {
        val content = "captured-content"
        val receipt = receiptFor(content)
        planted(receipt, content)
        val foreign = ReceiptReader(controlRoot) { _, expectedSize ->
            ByteArray(expectedSize.toInt()) { 'z'.code.toByte() }
        }

        val read = foreign.openCapture(receipt)

        val refusal = assertInstanceOf(CapturedBytesRefusal::class.java, read)
        assertTrue(refusal.message.contains("digesting to"), refusal.message)
        assertTrue(refusal.message.contains(receipt.blobId.value), refusal.message)
    }
}
