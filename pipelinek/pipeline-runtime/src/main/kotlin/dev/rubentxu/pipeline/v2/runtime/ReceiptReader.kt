package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.runtime.durable.WorkspaceResolver
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Reads a capture back from its digest address, verified against the receipt.
 *
 * The contract is `CaptureReceipt→CapturedBytesResult`. The address is resolved
 * from the receipt's own run and stage — a receipt names the location its bytes
 * live at, whatever adapter instance answers the read — and the same guards the
 * write applied hold the read: the zone must sit inside the retention tree, the
 * node at the address must be a regular file (a link planted there is refused,
 * never followed), and the bytes must carry the digest the receipt names before
 * any of them leaves the store. Verification and delivery share ONE opening
 * through [singleOpening]: the digest is computed over the exact bytes that
 * opening consumed, so no node swapped after the read can deliver bytes that
 * were not themselves verified. A receipt the stored bytes do not answer for —
 * a stale size, a foreign digest, an address holding nothing — is a typed
 * [CapturedBytesRefusal], never bytes under suspicion.
 *
 * The single opening is a port because the adapter entry that owns it stays
 * open for a test subclass to drive the swap window deterministically;
 * production binds the port to [readStoredBytesOnce]. The retention identity
 * travels as plain values: reading knows nothing of events, sinks or the
 * adapter that hosts it.
 */
internal class ReceiptReader(
    private val controlDirRoot: Path,
    private val workspaceBase: Path? = null,
    private val singleOpening: (blob: Path, expectedSize: Long) -> ByteArray,
) {

    /**
     * Reads back the captured bytes [receipt] names, verified over the one opening.
     *
     * The read is capped at [ArchiveArtifactsOperations.MAX_READ_BACK_BYTES] bytes
     * and at the receipt's own size: an address that holds more bytes than the
     * receipt names, fewer than it names, or a receipt naming more than the cap,
     * is refused rather than read. A failure of the opening itself is translated
     * beside the effect, as the same refusal, never as bytes under suspicion.
     */
    fun openCapture(receipt: CaptureReceipt): CapturedBytesResult {
        try {
            val resolver = WorkspaceResolver(controlDirRoot, workspaceBase)
            val archiveDir = resolver.resolveArchiveDir(receipt.runId, receipt.stageName)
            val blobDir = archiveDir.resolve(BLOB_ZONE)
            val retentionRoot = archiveDir.parent!!.parent.toRealPath()
            requireStoredInsideRetention(blobDir, retentionRoot)
            val blob = blobDir.resolve(receipt.blobId.value)
            if (!Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' holds no capture",
                )
            }
            if (!readAttributesNoFollow(blob).isRegularFile) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' is not a regular stored file",
                )
            }
            if (receipt.size > ArchiveArtifactsOperations.MAX_READ_BACK_BYTES) {
                return CapturedBytesRefusal(
                    "the receipt of '${receipt.name.value}' names ${receipt.size} bytes, " +
                        "over the read-back ceiling of ${ArchiveArtifactsOperations.MAX_READ_BACK_BYTES}",
                )
            }
            val delivered = singleOpening(blob, receipt.size)
            // The digest is taken over THE DELIVERED BYTES — the ones this call read
            // through the single authorized opening — never over a second read of the
            // path, which a node swapped in between could answer for with other bytes.
            val deliveredSha = Sha256.ofBytes(delivered)
            if (deliveredSha != receipt.blobId.value) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' holds bytes digesting to " +
                        "$deliveredSha, the receipt names ${receipt.blobId.value}",
                )
            }
            return CapturedBytes(delivered)
        } catch (e: Exception) {
            return CapturedBytesRefusal(
                "the capture of '${receipt.name.value}' could not be read back: ${e.message ?: "unknown"}",
            )
        }
    }

    companion object {

        /**
         * Opens the digest address ONCE and consumes exactly [expectedSize] bytes
         * through that single opening.
         *
         * The opening is the whole point: `NOFOLLOW_LINKS` makes the operating
         * system bind the channel to the node the address named at open time (a
         * final-symbolic link is refused at the open, on platforms whose file
         * store supports the option; one that does not throws here and the caller
         * answers with a refusal, never with link-followed bytes), the size is
         * fstat'd from that same channel, and the read cannot be diverted by
         * swapping the node afterwards — the channel holds the node. The
         * consumption is bounded: allocation happens only once the open's own
         * fstat confirms [expectedSize], the loop stops at that many bytes, and
         * one extra probe read refuses a node that GREW beyond the receipt's
         * promise instead of truncating it silently. An address that shrank
         * below the promise is refused the same way.
         */
        fun readStoredBytesOnce(blob: Path, expectedSize: Long): ByteArray {
            FileChannel.open(blob, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val storedSize = channel.size()
                if (storedSize != expectedSize) {
                    throw ArchiveCaptureRefusal(
                        "the address holds $storedSize bytes, the receipt names $expectedSize",
                    )
                }
                val bytes = ByteArray(expectedSize.toInt())
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) {
                        throw ArchiveCaptureRefusal(
                            "the address yielded ${buffer.position()} of the $expectedSize bytes the receipt names",
                        )
                    }
                }
                if (channel.read(ByteBuffer.allocate(1)) > 0) {
                    throw ArchiveCaptureRefusal(
                        "the address grew beyond the $expectedSize bytes the receipt names",
                    )
                }
                return bytes
            }
        }
    }
}
