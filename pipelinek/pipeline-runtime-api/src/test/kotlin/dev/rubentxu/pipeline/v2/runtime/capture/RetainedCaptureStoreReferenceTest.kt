package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Whether a digest address is adopted by a recorded capture.
 *
 * A failed capture consults this before taking a digest address back, so the answer
 * decides between tidiness and preservation: an adopted address stays readable under
 * the receipt that adopted it, an unowned one may go.
 */
class RetainedCaptureStoreReferenceTest {

    @TempDir
    lateinit var tempDir: Path

    private val controlRoot: Path get() = tempDir.resolve("control")
    private val blobDir: Path get() = controlRoot.resolve("artefacts/run-1/stage-a/_blobs")

    private fun record(sha: String, captureId: String = "capture-1") {
        Files.createDirectories(blobDir)
        Files.write(blobDir.resolve(sha), "bytes".toByteArray())
        RetainedCaptureStore(controlRoot).record(
            blobDir = blobDir,
            captureId = captureId,
            runId = "run-1",
            stageName = "stage-a",
            name = "report.txt",
            sha256 = sha,
            size = 5L,
        )
    }

    @Test
    fun `a recorded digest is adopted`() {
        val sha = Sha256.ofText("bytes")
        record(sha)

        assertTrue(
            RetainedCaptureStore(controlRoot).isReferenced(blobDir, sha),
            "the digest the record names belongs to the capture that recorded it",
        )
    }

    @Test
    fun `a digest with no record behind it belongs to nobody`() {
        Files.createDirectories(blobDir)
        val sha = Sha256.ofText("unrecorded")

        assertFalse(
            RetainedCaptureStore(controlRoot).isReferenced(blobDir, sha),
            "an address nobody recorded is free for the failed capture to take back",
        )
    }

    @Test
    fun `a digest that is not a digest is never adopted`() {
        assertFalse(RetainedCaptureStore(controlRoot).isReferenced(blobDir, "not-a-sha256"))
    }

    @Test
    fun `a missing record index adopts nothing`() {
        assertFalse(
            RetainedCaptureStore(controlRoot).isReferenced(blobDir, Sha256.ofText("bytes")),
            "no index, no adoption: there is no receipt that could name the address",
        )
    }
}
