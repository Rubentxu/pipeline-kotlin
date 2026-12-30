package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.runtime.capture.PreparedCapture
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import dev.rubentxu.pipeline.v2.runtime.capture.releaseOccupied
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * The first path segment the archive adapter reserves for its digest-addressed
 * capture zone. A workspace file whose visible name would land inside it cannot be
 * archived without occupying an address the receipts name, so such a capture is a
 * typed refusal, never a write.
 */
internal const val BLOB_ZONE = "_blobs"

/**
 * The budget one verified capture may retain while it copies.
 *
 * The three ceilings travel together because the copy charges them together, chunk by
 * chunk: [fileCap] caps this file, [totalMax] names the ceiling the message reports and
 * [totalRemaining] caps what this file may still spend of it.
 */
private data class CaptureBudget(val fileCap: Long, val totalMax: Long, val totalRemaining: Long)

/**
 * Where one capture stages and verifies. The five directories travel together
 * because a single entry decision checks the name against all of them: the
 * workspace it must stay inside, the zone its bytes land in and the root that
 * bounds both.
 */
internal data class StagingLayout(
    val workspace: Path,
    val workspaceReal: Path,
    val artifactDir: Path,
    val blobDir: Path,
    val retentionRoot: Path,
)

/**
 * Reads the attributes of [path] itself.
 *
 * With NOFOLLOW_LINKS a symbolic link is seen as the link node it is, never as the
 * file it points at, so one `isRegularFile` predicate refuses both the link and any
 * other special node planted where a capture needs a regular file.
 */
internal fun readAttributesNoFollow(path: Path): BasicFileAttributes =
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

/**
 * The bytes of a capture must land under the retention root, physically: a link
 * planted anywhere along the destination resolves the real path out of the store, and
 * [Path.startsWith] over real paths is what says so.
 */
internal fun requireStoredInsideRetention(path: Path, retentionRoot: Path) {
    if (!path.toRealPath().startsWith(retentionRoot)) {
        throw ArchiveCaptureRefusal("archive destination under '$path' resolves outside the retention root")
    }
}

/**
 * Stages one source outside the commitment: the single entry decision, the bounded
 * copy, the write-once sealing at the digest address and the verified staged copy
 * waiting for its visible name.
 *
 * The contract is `SourceRef+Layout→PreparedCapture`. The name is checked against
 * the workspace and the RESOLVED source must still live inside it before a byte is
 * retained, so a file substituted between selection and this call — a link grown at
 * the selected name, pointing outside — is refused here and its bytes never reach a
 * digest address. Sealing happens only on bytes this call copied and measured.
 *
 * The verified visible copy is the port [verifiedCopy] because the adapter entry
 * that owns it stays open for a test subclass to drive the failure after the blob
 * placement, deterministically; production binds the port to [copyVerified]. The
 * retention identity travels as plain values: staging knows nothing of events, sinks
 * or the adapter that hosts it.
 */
internal class SecureStaging(
    private val runId: String,
    private val stageName: String,
    private val verifiedCopy: (source: Path, dest: Path, expected: BoundedCopy, relativePath: String) -> Boolean,
) {

    /**
     * Stages one file outside the commitment: bounded copy, digest of the exact
     * retained bytes, write-once blob placement, and a verified staged copy
     * waiting for its visible name.
     *
     * No visible copy is touched and no record is written here: a preparation
     * that fails leaves the previous publication exactly where it was, and only
     * the commitment moves staged bytes into visible names.
     *
     * The single entry decision lives here: the name, the resolved source and the
     * budget are checked before a byte is retained, so callers stage without
     * preflighting. An address this call occupied but never registered is released
     * before the failure leaves: adopted ones stay, uncertain ones are conserved
     * and named, and leftovers travel after the cause that stopped the capture.
     */
    fun prepareOne(
        store: RetainedCaptureStore,
        file: Path,
        layout: StagingLayout,
        limits: ArchiveCaptureLimits?,
        retainedBytes: Long,
    ): PreparedCapture {
        val relativePath = layout.workspace.relativize(file)
        if (relativePath.nameCount == 0 || relativePath.isAbsolute || relativePath.startsWith("..")) {
            throw ArchiveCaptureRefusal("archived path '$relativePath' escapes the workspace root")
        }
        if (relativePath.getName(0).toString() == BLOB_ZONE) {
            throw ArchiveCaptureRefusal(
                "archived path '$relativePath' names the reserved digest-addressed zone '$BLOB_ZONE/'",
            )
        }
        if ('\n' in relativePath.toString() || '\r' in relativePath.toString()) {
            throw ArchiveCaptureRefusal("archived path '$relativePath' must not contain line separators")
        }
        // The walk bounded the NAME to the workspace, but a leaf symlink carries the
        // BYTES from wherever it points: the resolved source must live inside the
        // workspace root before any of its bytes are stored.
        if (!file.toRealPath().startsWith(layout.workspaceReal)) {
            throw ArchiveCaptureRefusal("archive source '$file' resolves outside the workspace root")
        }
        // The budget is charged BEFORE the copy when the source already shows the
        // size it will retain: a set that cannot fit is refused without retaining
        // a byte of it.
        if (limits != null) {
            val sourceSize = Files.size(file)
            if (sourceSize > limits.maxFileBytes) {
                throw ArchiveBudgetRefusal(
                    "'$relativePath' is $sourceSize bytes, over the ceiling of ${limits.maxFileBytes} " +
                        "per file; refusing to retain it",
                )
            }
            if (sourceSize > limits.maxTotalBytes - retainedBytes) {
                throw ArchiveBudgetRefusal(
                    "retaining '$relativePath' would take the capture over the ceiling of " +
                        "${limits.maxTotalBytes} bytes; refusing to retain it",
                )
            }
        }
        // The copy consumes the budget WHILE it retains: the per-file balance caps
        // this file, the remaining total caps the whole capture. Enforcement happens
        // inside the copy, so a source that grows past the ceiling mid-read is refused
        // at the crossing byte instead of after the store already holds it.
        val budget = CaptureBudget(
            fileCap = limits?.maxFileBytes ?: Long.MAX_VALUE,
            totalMax = limits?.maxTotalBytes ?: Long.MAX_VALUE,
            totalRemaining = if (limits == null) Long.MAX_VALUE else limits.maxTotalBytes - retainedBytes,
        )
        // The zone the digests name must itself live inside the retention tree: a link
        // planted at the zone's position would otherwise stage bytes outside it.
        Files.createDirectories(layout.blobDir)
        requireStoredInsideRetention(layout.blobDir, layout.retentionRoot)
        val staging = Files.createTempFile(layout.blobDir, ".capture-", ".tmp")
        val staged = try {
            BoundedCopier.copyBounded(
                file,
                staging,
                budget.fileCap,
                budget.totalMax,
                budget.totalRemaining,
                relativePath.toString(),
            )
        } catch (failure: Exception) {
            discardPartialCopy(staging, failure)
            throw failure
        }
        val secured = try {
            secureStagedBlob(staging, staged, layout.blobDir, relativePath.toString())
        } catch (failure: Exception) {
            discardPartialCopy(staging, failure)
            throw failure
        }
        // The visible name is staged, not published: the commitment moves this copy
        // into place, so the previous publication stays readable until the batch
        // commits. The bytes come from the digest address — the write-once copy the
        // receipt will name — verified again on the way out.
        var stagedVisible: Path? = null
        try {
            stagedVisible = Files.createTempFile(layout.artifactDir, ".staged-", ".tmp")
            verifiedCopy(secured.blob, stagedVisible, staged, relativePath.toString())
        } catch (failure: Exception) {
            stagedVisible?.let { discardPartialCopy(it, failure) }
            if (secured.occupiedByUs) {
                // The blob placement already happened and no record names it yet:
                // without this release the address would stay behind unowned.
                // Adoption decides, under the same rules as the batch take-back.
                val released = store.releaseOccupied(layout.blobDir, secured.blob, failure)
                if (released.residue.isNotEmpty()) failure.addSuppressed(ArchiveResiduePending(released.residue))
                if (released.conserved.isNotEmpty()) failure.addSuppressed(ConservedAddresses(released.conserved))
            }
            throw failure
        }
        return PreparedCapture(
            captureId = ArtifactId.mint().value,
            runId = runId,
            stageName = stageName,
            name = relativePath.toString(),
            sha256 = staged.sha256,
            size = staged.size,
            stagedVisible = checkNotNull(stagedVisible) { "staged visible copy missing after successful staging" },
            visibleTarget = layout.artifactDir.resolve(relativePath),
            occupiedBlob = if (secured.occupiedByUs) secured.blob else null,
        )
    }

    /**
     * What securing one staged copy in its digest address decided.
     *
     * [occupiedByUs] tells the commitment whether the address is this attempt's to
     * take back: only the attempt whose move placed the bytes owns the address, and
     * an address another capture held already — or won concurrently — is never this
     * attempt's to remove.
     */
    private data class SecuredBlob(val blob: Path, val occupiedByUs: Boolean)

    /**
     * Copies the staged bytes to their digest address, write-once.
     *
     * The address `<blobDir>/<sha256>` is an identity of content, never a mutable
     * position: a file already holding that address is left untouched (two captures of
     * the same content share one address by construction), and only an address nobody
     * holds yet is created — by moving the measured staging copy atomically. A
     * non-regular node planted at the address is refused, not written through.
     */
    private fun secureStagedBlob(
        staging: Path,
        staged: BoundedCopy,
        blobDir: Path,
        relativePath: String,
    ): SecuredBlob {
        val blob = blobDir.resolve(staged.sha256)
        if (Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) {
            if (!readAttributesNoFollow(blob).isRegularFile) {
                throw ArchiveCaptureRefusal(
                    "digest address for '$relativePath' is not a regular stored file: refusing to write through it",
                )
            }
            // The address already held the bytes: the staging copy served its
            // purpose and never becomes the receipt's bytes.
            Files.deleteIfExists(staging)
            return SecuredBlob(blob, occupiedByUs = false)
        }
        try {
            Files.move(staging, blob, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: FileAlreadyExistsException) {
            // A concurrent capture of the same content reached the address first: the
            // digest IS the identity, and every write to an address moves a staging copy
            // measured by the copy above, so the address names the same bytes this
            // capture retained.
            Files.deleteIfExists(staging)
            return SecuredBlob(blob, occupiedByUs = false)
        }
        // The address is this attempt's from the moment its own move occupied it: a
        // capture that fails later must not leave bytes behind under a name no receipt
        // holds.
        return SecuredBlob(blob, occupiedByUs = true)
    }

    companion object {

        /**
         * Streams [source] to [dest], refusing unless [dest] holds exactly [expected].
         *
         * Returns whether this call wrote: a target already holding the staged bytes is kept
         * closed, which keeps the write-once sharing of identical captures. A partial copy
         * is removed before any refusal leaves, so a failed verification never retains bytes
         * the receipt must not name.
         */
        fun copyVerified(source: Path, dest: Path, expected: BoundedCopy, relativePath: String): Boolean {
            if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
                // NOFOLLOW: under that option a symbolic link is not `isRegularFile`, so one
                // predicate refuses both the link — whose write would land outside the store —
                // and any other special node at the position the capture wants for itself.
                // The size is read before any content: only a target holding exactly the
                // staged size is ever hashed.
                if (!readAttributesNoFollow(dest).isRegularFile) {
                    throw ArchiveCaptureRefusal(
                        "archive target for '$relativePath' is not a regular stored file: refusing to write through it",
                    )
                }
                if (Files.size(dest) == expected.size && Sha256.ofFile(dest) == expected.sha256) {
                    return false
                }
            }
            val digest = Sha256.newDigest()
            var count = 0L
            try {
                Files.newInputStream(source).use { input ->
                    Files.newOutputStream(
                        dest,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                    ).use { output ->
                        val chunk = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(chunk)
                            if (read <= 0) break
                            output.write(chunk, 0, read)
                            digest.update(chunk, 0, read)
                            count += read
                        }
                    }
                }
            } catch (failure: Exception) {
                discardPartialCopy(dest, failure)
                throw failure
            }
            if (count != expected.size || Sha256.finish(digest) != expected.sha256) {
                val failure = ArchiveCaptureRefusal(
                    "captured bytes for '$relativePath' do not match the staged copy after the copy",
                )
                discardPartialCopy(dest, failure)
                throw failure
            }
            return true
        }
    }
}
