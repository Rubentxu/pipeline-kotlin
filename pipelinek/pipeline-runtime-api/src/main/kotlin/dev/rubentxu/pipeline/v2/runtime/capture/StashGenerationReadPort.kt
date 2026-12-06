package dev.rubentxu.pipeline.v2.runtime.capture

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
 * The identity of one generation of one stash: the run that took it, the name it was taken
 * under and the generation number the `StashCreated` event of that capture states.
 *
 * Nothing here is checked at construction: an identity that cannot name a stash — a run id
 * or a name that is not a single path segment, a generation below `1` — is answered by the
 * port with [StashGenerationRefusal.UnknownGeneration], because the identity comes from
 * the outside and a refusal is an answer a consumer can branch on.
 */
data class StashGenerationId(val runId: String, val name: String, val generation: Int)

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
    fun open(id: StashGenerationId): StashGenerationResult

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
 * Incremental access to individual files of a retained generation.
 *
 * The retained store requires a trusted local filesystem: standard JVM file opens cannot
 * atomically refuse a FIFO without potentially blocking while opening it. A process able to
 * replace retained files can therefore stall an open; cancellation cannot be guaranteed to
 * interrupt such an operating-system call.
 */
interface StashGenerationStreamReadPort {
    /** Resolves the generation and checks its tree without gathering its contents. */
    fun openGenerationStream(id: StashGenerationId): StashGenerationStreamResult
}

/** A generation's recorded file metadata and its incremental reader, or a refusal. */
sealed interface StashGenerationStreamResult {
    /**
     * Each file must be read to completion to establish its digest; partial bytes are provisional.
     * Close this handle when finished to release the generation's retained directory. Closing it
     * prevents later opens but does not close file streams already handed to the caller.
     */
    class Content @JvmOverloads constructor(
        val id: StashGenerationId,
        val files: List<StashStreamFile>,
        private val release: () -> Unit = {},
    ) : StashGenerationStreamResult, java.io.Closeable {
        override fun close() = release()
    }
    /** The generation or its tree cannot be resolved. */
    class Refused(val refusal: StashGenerationRefusal) : StashGenerationStreamResult
}

/**
 * A retained file with expected identity; each opened stream must be closed by its caller.
 * The provider's opener must verify size and digest before successful completion and close
 * its source on failure. Until completion the bytes are provisional.
 */
class StashStreamFile(
    val relPath: String,
    val sha256: String,
    val sizeBytes: Long,
    val executable: Boolean,
    private val opener: () -> java.io.InputStream,
) {
    /** Opens the retained file; EOF verifies the bytes, and errors throw IOException. */
    fun open(): java.io.InputStream = opener()
}

/** The closed answer of a read-back by generation. */
sealed interface StashGenerationResult {

    /**
     * Every file of the generation, each verified against the digest and the size its
     * capture recorded, in the order the capture recorded them.
     */
    class Content(val id: StashGenerationId, val files: List<StashFileContent>) : StashGenerationResult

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
    val id: StashGenerationId

    /**
     * Nothing in the store is recorded under this identity: the run, the name or the
     * generation does not exist there, or the identity cannot name a location at all.
     */
    class UnknownGeneration(override val id: StashGenerationId) : StashGenerationRefusal

    /**
     * The generation exists but cannot be handed out: its record is missing or malformed,
     * its tree holds a file the record does not name or misses one it names, a node is not a
     * regular file, a size differs from the record, or the total exceeds
     * [StashGenerationReadPort.MAX_READ_BACK_BYTES]. [detail] names the fact.
     */
    class Unreadable(override val id: StashGenerationId, val detail: String) : StashGenerationRefusal

    /**
     * The stored bytes of [relPath] digest to something other than what the capture
     * recorded, so the generation is not handed out. [actualSha256] is the digest of the
     * bytes found.
     */
    class Diverged(
        override val id: StashGenerationId,
        val relPath: String,
        val expectedSha256: String,
        val actualSha256: String,
    ) : StashGenerationRefusal
}
