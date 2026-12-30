package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputRefusal
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The on-disk shape of one stream directory: where its files live, under one set of names.
 *
 * One owner for the directory's internal names: a second copy anywhere else would be free to
 * disagree with this one about what a stream is made of — which segment file it writes, which
 * record says how far it committed, which file names its owner. The store reaches every file of a
 * stream through this shape, and the shape is built in exactly two places ([StreamOwnership.layout]
 * from a stream identity, [StreamOwnership.layoutFor] from a directory already on disk).
 */
internal data class StreamLayout(
    val streamDir: Path,
    val segmentFile: Path,
    val commitFile: Path,
    val reservationFile: Path,
    val sealedDir: Path,
    /**
     * The marker saying "no further bytes will be written to this stream".
     * Deliberately NOT named `sealed`: [sealedDir] holds ROTATED SEGMENTS (`$base-$length.sealed`),
     * which is an unrelated fact about storage geometry. Two meanings of "sealed" in one layout is
     * how a reader ends up trusting the wrong file, so the stream-level marker says what it is.
     */
    val streamSealMarker: Path,
    /**
     * The exclusive, kernel-held ownership of this stream.
     * Held from `reserve()` until `commit()`/`abandon()`, so its presence answers the only
     * question recovery cannot answer from file contents alone: is there a writer ALIVE right now?
     * The kernel releases it when the owning process dies and refuses it to a second process
     * while the first lives, which is the distinction recovery needs and which no mtime, PID or
     * heartbeat supplies without a clock and a staleness policy.
     */
    val ownershipFile: Path,
    /**
     * The identity that owns this directory.
     *
     * The directory's NAME is folded, and the fold loses information: two different identities
     * can land in the same directory. This file holds the identity the bytes belong to, so the
     * store can tell "these bytes are mine" from "these bytes are the ones next door" instead
     * of answering both questions with the same directory.
     *
     * It is written ONCE, by the writer that creates the directory, and never rewritten: the
     * owner of a directory does not change while it holds bytes.
     */
    val ownerRecord: Path,
)

/**
 * Who may touch a stream directory, and under which exclusion: the stream's key, its owner
 * record and its lock, under one authority.
 *
 * ## The three facts this object joins
 * - **Identity** — [streamKey] folds a stream identity to the canonical name that is both its
 *   directory name and its lock key, so the writer of a stream and a retention pass that reaches
 *   the same directory by name contend for the SAME exclusion ([StreamLocks]).
 * - **Ownership** — [claim] records which identity a directory belongs to, the first writer
 *   claims it and the record is written once; [foreignRefusal] is the read-side mirror, refusing
 *   a reader whose stream is not the identity the directory records.
 * - **Exclusion** — [withLock] runs a block holding the stream's guard, handing the shared
 *   [StreamLocks] registry the canonical key. The registry stays handed-in, not created here,
 *   for the reason [StreamLocks] records: the reader and the writer of one root are different
 *   stores and must exclude each other.
 *
 * The store keeps the bytes, the recovery and the retention; it asks this object who a stream
 * is, who owns its directory and which exclusion serialises access to it. The directory naming
 * and the owner-record format therefore live in exactly one place, and a change to either is
 * made once.
 *
 * The pure half of the ownership rule — what an absent, matching or foreign record means for a
 * claim — is [decideStreamDirectoryOwnership]; this class performs it against the directory.
 *
 * @param root the control root whose `streams` directory holds every stream directory.
 * @param streamLocks the exclusion registry of this root, shared with the root's other stores.
 */
internal class StreamOwnership(
    private val root: Path,
    private val streamLocks: StreamLocks,
) {

    /** The directory that holds every stream directory of this root. */
    fun streamRoot(): Path = root.resolve(STREAMS_DIR)

    /** The [StreamLayout] of [stream], under `<root>/streams/<key>`. */
    fun layout(stream: OutputStreamId): StreamLayout = layoutFor(streamRoot().resolve(streamKey(stream)))

    /**
     * The [StreamLayout] of a stream directory already located on disk.
     * Shared by [layout] and by the passes that reach a stream by directory — retention and
     * recovery scan the streams directory rather than reconstructing an identity, which the
     * folded name does not allow.
     */
    fun layoutFor(dir: Path): StreamLayout = StreamLayout(
        streamDir = dir,
        segmentFile = dir.resolve("cur.seg"),
        commitFile = dir.resolve("cur.cmt"),
        reservationFile = dir.resolve("cur.res"),
        sealedDir = dir.resolve(SEALED_DIR),
        streamSealMarker = dir.resolve(STREAM_SEAL_MARKER),
        ownershipFile = dir.resolve(OWNERSHIP_FILE),
        ownerRecord = dir.resolve(OWNER_RECORD),
    )

    /**
     * The canonical key of a stream: the folded name that also names its directory.
     * [layout] resolves the directory with exactly this fold, so a writer, a reader and
     * the retention pass — which reaches the same directory by directory name — compute the
     * same key for the same stream, and therefore contend for the same lock instead of
     * holding two.
     */
    fun streamKey(stream: OutputStreamId): String = safeStreamName(stream.value)

    /**
     * Run [block] holding the guard of [stream]: the exclusion of the directory the stream
     * folds to, taken in the root's shared [StreamLocks] registry under its canonical key.
     * Returns whatever [block] returns, and releases the guard on every exit path.
     */
    fun <T> withLock(stream: OutputStreamId, block: () -> T): T =
        streamLocks.withLock(streamKey(stream)) { block() }

    /**
     * The identity that owns [layout]'s directory, or `null` when the directory names nobody.
     *
     * A directory written before this store recorded its owner names nobody, and its first writer
     * claims it. A record that EXISTS and cannot be read is not an absent record: the store
     * cannot know whose bytes those are, and a store that cannot know refuses instead of
     * guessing — so the read failure travels to the caller rather than being swallowed here.
     */
    fun recordedOwner(layout: StreamLayout): String? {
        val record = layout.ownerRecord
        if (!Files.exists(record)) return null
        return Files.readString(record)
    }

    /**
     * Take the directory of [stream], or refuse it.
     *
     * The writer that creates the directory claims it, and the claim is written once. A writer
     * whose identity is not the one on record is refused, and its refusal changes nothing on
     * disk: two identities that fold to the same name are two streams, and a directory that
     * holds both of their bytes cannot attribute either of them afterwards.
     *
     * @throws StreamDirectoryOwnedByAnotherIdentity when the directory records a different identity.
     */
    fun claim(layout: StreamLayout, stream: OutputStreamId) {
        when (val ownership = decideStreamDirectoryOwnership(recordedOwner(layout), stream.value)) {
            StreamDirectoryOwnership.Owned -> Unit
            StreamDirectoryOwnership.Unclaimed -> writeOwnerRecord(layout, stream.value)
            is StreamDirectoryOwnership.Foreign ->
                throw StreamDirectoryOwnedByAnotherIdentity(ownership.owner, ownership.claimer)
        }
    }

    /**
     * Write the owner record, atomically.
     *
     * The record is read by other processes, so a reader must never see half of it: it is written
     * to a temporary file and moved into place, the same way the committed offset is.
     */
    private fun writeOwnerRecord(layout: StreamLayout, owner: String) {
        val temp = Files.createTempFile(layout.streamDir, "owner-", ".id")
        try {
            Files.writeString(temp, owner)
            try {
                Files.move(
                    temp,
                    layout.ownerRecord,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, layout.ownerRecord, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /**
     * The refusal that says the bytes at this address belong to another stream, or `null` when
     * the directory either holds this stream's bytes or names nobody at all.
     *
     * An owner record that exists and cannot be read is a storage refusal, never an absent
     * record: answering with bytes whose owner is unknown is the failure this refusal exists
     * to prevent.
     */
    fun foreignRefusal(layout: StreamLayout, stream: OutputStreamId): OutputRefusal? {
        val owner = try {
            recordedOwner(layout)
        } catch (failure: IOException) {
            return OutputRefusal.StorageError(
                "the owner record of ${layout.streamDir.fileName} cannot be read: ${failure.message}",
            )
        }
        if (owner == null || owner == stream.value) return null
        return OutputRefusal.ForeignStream(expected = stream, actual = OutputStreamId(owner))
    }

    internal companion object {
        const val STREAMS_DIR = "streams"
        const val SEALED_DIR = "segments"

        /**
         * Per-stream marker recording that no further bytes will be written. Distinct from
         * [SEALED_DIR], which names ROTATED SEGMENTS — see [StreamLayout.streamSealMarker].
         */
        const val STREAM_SEAL_MARKER = "stream.seal"

        /**
         * The exclusive, kernel-held ownership file per stream. Never read as content: it exists to
         * be LOCKED, and its bytes are meaningless. See [StreamLayout.ownershipFile].
         */
        const val OWNERSHIP_FILE = "cur.own"

        /**
         * The file that names the identity a stream directory belongs to.
         *
         * Written once, by the writer that creates the directory, and read by every reader and
         * writer that finds the directory. See [StreamLayout.ownerRecord].
         */
        const val OWNER_RECORD = "stream.id"
    }
}
