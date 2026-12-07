package dev.rubentxu.pipeline.v2.runtime.capture

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Objects

/**
 * The id under which a build advertises the read-back of captured content by capture
 * identity.
 *
 * A consumer asks the build's capability catalogue for this id before it relies on
 * [CapturedContentReadPort]: a build that does not list it cannot serve the read-back,
 * and the consumer learns that from the catalogue instead of from a failure at the first
 * read.
 */
const val CAPTURED_CONTENT_READ_CAPABILITY_ID: String = "artifact.capture.read.v1"

/**
 * Opens the content an archive step captured, by the identity of the capture.
 *
 * The answer is about THE CAPTURE, never about the workspace: the bytes returned are the
 * ones the capture secured, so a file that was archived and then deleted or replaced is
 * read back with the content it had when it was captured. The port needs the retained
 * control root and a capture identity — the run's workspace is never reconstructed.
 *
 * Implementations never throw for a capture they cannot serve: the failure is a typed
 * [CapturedContentResult.Refused]. They never hand out bytes whose digest differs from the
 * one the capture recorded.
 */
interface CapturedContentReadPort {

    /**
     * Reads the content of the capture identified by [captureId].
     *
     * The identity is the one the capture published on its durable archive event entry. A
     * blank, malformed or unknown identity is [CapturedContentRefusal.UnknownCapture]; a
     * capture whose retained bytes cannot be read, are over [MAX_READ_BACK_BYTES] or no
     * longer match the recorded digest is refused with the fact that failed.
     */
    fun open(captureId: String): CapturedContentResult

    /** The limits every implementation of the port honours. */
    companion object {
        /**
         * The largest capture one read-back answers for, in bytes.
         *
         * The read holds the whole capture in memory, so the contract states the ceiling
         * instead of letting the machine decide by exhausting itself. A larger capture stays
         * retained and true; it is only not handed out in one read.
         */
        const val MAX_READ_BACK_BYTES: Long = 1_073_741_824L
    }
}

/**
 * Incremental capture read-back by capture identity, independent of the bounded array contract.
 *
 * Like [CapturedContentReadPort], the answer is about THE CAPTURE and never reconstructs the
 * workspace. Bytes are read incrementally through the caller-owned stream in
 * [CapturedContentStreamResult.Content], without buffering the whole capture in memory or
 * enforcing [CapturedContentReadPort.MAX_READ_BACK_BYTES].
 *
 * Implementations never throw for a capture they cannot serve at lookup time: they return
 * [CapturedContentStreamResult.Refused].
 *
 * The read needs a TRUSTED LOCAL CONTROL ROOT. Java 21 standard NIO cannot issue an open that
 * checks the kind of a node and does not wait for one, so a writer able to replace the retained
 * file between the check of its kind and the open of it can still make the open wait for a
 * writer to appear; a control root whose contents only a trusted principal can modify takes
 * that writer out of the scope of the threat. What the port holds in every case is narrower
 * and is not conditional: a node that is not a regular file is refused and never served, and
 * the bytes are verified against the digest the capture recorded when the read reaches its
 * end, so a read that does not reach its end delivers nothing the consumer may keep.
 */
interface CapturedContentStreamReadPort {

    /**
     * Opens a verifiable stream for the capture identified by [captureId].
     *
     * A blank, malformed or unknown identity returns [CapturedContentRefusal.UnknownCapture]; a
     * capture whose record or retained file cannot be opened safely returns
     * [CapturedContentRefusal.Unreadable].
     */
    fun openStream(captureId: String): CapturedContentStreamResult
}

/** The closed answer of an incremental capture read-back: an opened stream or a refusal. */
sealed interface CapturedContentStreamResult {

    /**
     * Capture metadata and a stream whose size and digest are verified on reaching EOF.
     *
     * Bytes read before EOF are provisional and must be discarded if reading fails or is abandoned.
     * The caller must close `stream` in all outcomes to release the underlying file handle.
     */
    class Content(
        val captureId: String,
        val runId: String,
        val stageName: String,
        val name: String,
        val sha256: String,
        val sizeBytes: Long,
        val stream: InputStream,
    ) : CapturedContentStreamResult

    /** The capture could not be opened; `refusal` names the fact that stopped it. */
    class Refused(val refusal: CapturedContentRefusal) : CapturedContentStreamResult
}

/**
 * Verifies an incremental retained read at its end. Bytes read before completion are
 * provisional; callers must discard them when reading fails or is abandoned. Closing early
 * releases the source without claiming verification. Read errors close the source.
 */
internal class VerifiedRetainedInputStream(
    private val source: InputStream,
    private val expectedSize: Long,
    private val expectedSha256: String,
) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0L
    private var closed = false
    private var verified = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        Objects.checkFromIndexSize(offset, length, bytes.size)
        if (closed && !verified) throw IOException("the retained stream is closed")
        if (length == 0) return 0
        if (verified) return -1
        try {
            val remaining = expectedSize - count
            val toRead = minOf(length.toLong(), remaining).toInt()
            val read = if (toRead > 0) source.read(bytes, offset, toRead) else 0
            if (read < 0 && count != expectedSize) throw IOException("the retained content ended early")
            if (read > 0) {
                digest.update(bytes, offset, read)
                count += read
            }
            if (count == expectedSize) {
                if (source.read() != -1) throw IOException("the retained content exceeded its recorded size")
                val actual = HexFormat.of().formatHex(digest.digest())
                if (actual != expectedSha256) throw IOException("the retained content digest differs: $actual")
                verified = true
                close()
            }
            return if (verified && read == 0) -1 else read
        } catch (failure: Throwable) {
            try {
                close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            source.close()
        }
    }
}

/** The closed answer of a read-back by capture identity. */
sealed interface CapturedContentResult {

    /**
     * The captured bytes, verified against the digest the capture recorded.
     *
     * [name] is the visible name the capture was taken under: a description, not an
     * identity — [captureId] and [sha256] are the identities of the capture and of the
     * bytes. The array is the caller's own copy.
     */
    class Content(
        val captureId: String,
        val runId: String,
        val stageName: String,
        val name: String,
        val sha256: String,
        val bytes: ByteArray,
    ) : CapturedContentResult

    /** The read-back was refused; [refusal] says which fact stopped it. */
    class Refused(val refusal: CapturedContentRefusal) : CapturedContentResult
}

/** The reasons a read-back is refused; each is a fact a consumer can branch on. */
sealed interface CapturedContentRefusal {

    /** Nothing in the retention tree is recorded under this capture identity. */
    class UnknownCapture(val captureId: String) : CapturedContentRefusal

    /**
     * The capture is recorded but its bytes cannot be handed out: the address holds nothing,
     * is not a regular file, has a size that differs from the record, or exceeds
     * [CapturedContentReadPort.MAX_READ_BACK_BYTES]. [detail] names the fact.
     */
    class Unreadable(val captureId: String, val detail: String) : CapturedContentRefusal

    /**
     * The retained bytes digest to something other than what the capture recorded, so they
     * are not handed out. [actualSha256] is the digest of the bytes found.
     */
    class Diverged(val captureId: String, val expectedSha256: String, val actualSha256: String) :
        CapturedContentRefusal
}
