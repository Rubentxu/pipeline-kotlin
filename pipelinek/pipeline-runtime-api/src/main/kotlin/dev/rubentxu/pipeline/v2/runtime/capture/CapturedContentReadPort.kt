package dev.rubentxu.pipeline.v2.runtime.capture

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
