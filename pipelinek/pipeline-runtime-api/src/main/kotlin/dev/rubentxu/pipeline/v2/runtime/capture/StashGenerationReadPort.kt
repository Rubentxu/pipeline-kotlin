package dev.rubentxu.pipeline.v2.runtime.capture

import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/**
 * The id under which a build advertises the read-back of a stash by generation.
 *
 * A consumer asks the build's capability catalogue for this id before it relies on
 * [StashGenerationReadPort] or on the `generation` a `StashCreated` event carries: a build
 * that does not list it neither states the generation of a stash nor serves its bytes, and
 * the consumer learns that from the catalogue instead of from a failed read.
 */
const val STASH_GENERATION_READ_CAPABILITY_ID: String = "stash.generation.read.v1"

/**
 * The identity of one generation of one stash inside a run's retained stash store: the run
 * that took it, the name it was taken under and the generation number the `StashCreated`
 * event of that capture states.
 *
 * The generation is numbered from one per run and name, inside that run's store. A later
 * execution of the same run numbers from one again, so this identity names a place in one
 * run's retained store and nothing wider: it carries no attempt epoch, and by itself it does
 * not order generations taken by different executions. An outside custody that keeps
 * generations across executions pairs the generation number with the epoch of the execution
 * that captured it, and orders by that pair; the pair, not this identity, is the identity
 * that travels across that boundary.
 *
 * Nothing here is checked at construction: an identity that cannot name a stash — a run id
 * or a name that is not a single path segment, a generation below `1` — is answered by the
 * port with [StashGenerationRefusal.UnknownGeneration], because the identity comes from
 * the outside and a refusal is an answer a consumer can branch on.
 */
data class RetainedStashGenerationId(val runId: String, val name: String, val generation: Int)

/**
 * Opens one generation of a stash, by its identity, from a retained control root.
 *
 * The answer is about THE GENERATION, never about the workspace it was taken from: a
 * generation is immutable once published, so the bytes returned are the ones the capture
 * secured, whatever the run did to its workspace or to the name afterwards. A later
 * restash of the same name is a later generation and does not change this one.
 *
 * Implementations never throw for a generation they cannot serve: the failure is a typed
 * [StashGenerationResult.Refused]. They never hand out a file whose digest differs from
 * the one the capture recorded, and they hand out the whole generation or nothing.
 *
 * What the port does NOT do: it does not move, copy or delete anything, it does not decide
 * who may read a generation, and it does not read the generation a name currently points
 * at — the caller names the generation it wants.
 */
interface StashGenerationReadPort {

    /**
     * Reads every file of the generation [id] names.
     *
     * An identity that names nothing in the store is
     * [StashGenerationRefusal.UnknownGeneration]; a generation whose record or files cannot
     * be served, or whose total size exceeds [MAX_READ_BACK_BYTES], is
     * [StashGenerationRefusal.Unreadable]; a file whose bytes no longer match the recorded
     * digest is [StashGenerationRefusal.Diverged].
     */
    fun open(id: RetainedStashGenerationId): StashGenerationResult

    /** The limits every implementation of the port honours. */
    companion object {
        /**
         * The largest generation one read-back answers for, in bytes, summed over its files.
         *
         * The read holds the whole generation in memory, so the contract states the ceiling
         * instead of letting the machine decide by exhausting itself. A larger generation
         * stays stored and true; it is only not handed out in one read.
         */
        const val MAX_READ_BACK_BYTES: Long = 1_073_741_824L
    }
}

/**
 * Opens one generation of a retained stash for incremental, per-file streaming.
 *
 * Unlike [StashGenerationReadPort.open], this port validates the generation record and tree
 * inventory without loading the file contents into memory or enforcing
 * [StashGenerationReadPort.MAX_READ_BACK_BYTES]. Each file is read incrementally via
 * [StashStreamFile.open] and verified for size and digest upon reaching EOF.
 *
 * The read needs a TRUSTED LOCAL CONTROL ROOT. Java 21 standard NIO cannot issue an open that
 * checks the kind of a node and does not wait for one — an anchored directory stream anchors the
 * DIRECTORY and not the open of a file inside it — so a writer able to swap a regular file for a
 * FIFO between the check of its kind and the open of it can still make the open wait for a
 * writer to appear; a control root whose contents only a trusted principal can modify takes
 * that writer out of the scope of the threat. Where the filesystem offers no directory
 * file-descriptor anchoring, the store validates the canonical path of every node instead.
 *
 * What the port holds in every case is narrower and is not conditional: a node that is not a
 * regular file is refused and never served, a node that resolves outside the control root is
 * refused, and the bytes are verified against the digest the record states when the read reaches
 * its end, so a read that does not reach its end delivers nothing the consumer may keep.
 */
interface StashGenerationStreamReadPort {

    /**
     * Resolves the generation [id] and inventories its tree without gathering file bytes.
     *
     * An unknown or unnameable identity returns [StashGenerationRefusal.UnknownGeneration]; a
     * missing or malformed record or an inconsistent tree returns
     * [StashGenerationRefusal.Unreadable].
     */
    fun openGenerationStream(id: RetainedStashGenerationId): StashGenerationStreamResult
}

/** The closed answer of an incremental stash generation read-back: an opened handle or a refusal. */
sealed interface StashGenerationStreamResult {

    /**
     * The recorded files of the generation, ready to be opened incrementally.
     *
     * Each file's stream must be read to EOF to verify its size and digest; bytes read before
     * EOF are provisional and must be discarded if reading fails or is abandoned. Call [close]
     * when finished to release any retained directory anchor. Closing prevents later
     * [StashStreamFile.open] calls, while already-opened streams remain owned and closeable by
     * their callers.
     */
    class Content @JvmOverloads constructor(
        val id: RetainedStashGenerationId,
        val files: List<StashStreamFile>,
        private val release: () -> Unit = {},
    ) : StashGenerationStreamResult, Closeable {
        override fun close() = release()
    }

    /** The generation or its tree could not be opened; `refusal` names the fact that stopped it. */
    class Refused(val refusal: StashGenerationRefusal) : StashGenerationStreamResult
}

/**
 * One retained file in a stash generation with expected identity and incremental stream access.
 *
 * Each stream returned by [open] must be closed by its caller to release the underlying file
 * handle. Implementations verify size and digest before completion and close the underlying
 * source on error or early close; until EOF, delivered bytes are provisional.
 */
class StashStreamFile(
    val relPath: String,
    val sha256: String,
    val sizeBytes: Long,
    val executable: Boolean,
    private val opener: () -> InputStream,
) {
    /**
     * Opens an incremental stream for this retained file; EOF verifies size and digest, and
     * reading or validation failures throw [IOException].
     */
    fun open(): InputStream = opener()
}

/** The closed answer of a read-back by generation. */
sealed interface StashGenerationResult {

    /**
     * Every file of the generation, each verified against the digest and the size its
     * capture recorded, in the order the capture recorded them.
     */
    class Content(val id: RetainedStashGenerationId, val files: List<StashFileContent>) : StashGenerationResult

    /** The read-back was refused; [refusal] says which fact stopped it. */
    class Refused(val refusal: StashGenerationRefusal) : StashGenerationResult
}

/**
 * One file of a stash generation, with the bytes the capture secured.
 *
 * [relPath] is the path relative to the directory the stash was taken from, with `/` as
 * the separator; [sha256] is the lowercase hex digest of [bytes]; [executable] says whether
 * the stored file carries the owner's execute permission. The array is the caller's own
 * copy.
 */
class StashFileContent(
    val relPath: String,
    val sha256: String,
    val executable: Boolean,
    val bytes: ByteArray,
) {
    /** The number of bytes of the file. */
    val sizeBytes: Long get() = bytes.size.toLong()
}

/** The reasons a read-back by generation is refused; each is a fact a consumer can branch on. */
sealed interface StashGenerationRefusal {

    /** The generation it is about. */
    val id: RetainedStashGenerationId

    /**
     * Nothing in the store is recorded under this identity: the run, the name or the
     * generation does not exist there, or the identity cannot name a location at all.
     */
    class UnknownGeneration(override val id: RetainedStashGenerationId) : StashGenerationRefusal

    /**
     * The generation exists but cannot be handed out: its record is missing or malformed,
     * its tree holds a file the record does not name or misses one it names, a node is not a
     * regular file, a size differs from the record, or the total exceeds
     * [StashGenerationReadPort.MAX_READ_BACK_BYTES]. [detail] names the fact.
     */
    class Unreadable(override val id: RetainedStashGenerationId, val detail: String) : StashGenerationRefusal

    /**
     * The stored bytes of [relPath] digest to something other than what the capture
     * recorded, so the generation is not handed out. [actualSha256] is the digest of the
     * bytes found.
     */
    class Diverged(
        override val id: RetainedStashGenerationId,
        val relPath: String,
        val expectedSha256: String,
        val actualSha256: String,
    ) : StashGenerationRefusal
}
