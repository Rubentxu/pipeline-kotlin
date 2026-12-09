package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/**
 * The retention tree's index of captures, readable by capture identity.
 *
 * The retention layout is `<controlRoot>/artefacts/<runId>/<stage>/` holding the visible
 * copies, with the write-once digest addresses under `_blobs/<sha256>` and one small
 * record per capture under `_blobs/captures/<captureId>`. The archive step writes the
 * record with [record] once the digest address holds the verified bytes; [open] resolves a
 * capture identity through that record, so a consumer that retained only the control root
 * and the identity reads the captured content without the workspace that produced it.
 *
 * The record is located by where it is found, not by what it says: the digest address is
 * always the sibling of the record's own directory, so a corrupted record cannot point the
 * read outside the retention tree. Every read honours the write-side guards — the zone
 * must sit physically inside the retention root, nothing is followed through a final
 * symbolic link, and the bytes delivered are the bytes that were digested.
 *
 * The control root must be a trusted local directory, for the reason
 * [CapturedContentStreamReadPort] states: the read resolves the digest address by path,
 * and Java 21 standard NIO has no open that checks the kind of a node and does not wait
 * for one.
 */
/**
 * How the record index answers the ownership of one digest address.
 *
 * The answer decides between tidiness and preservation: an unowned address may go
 * back with the failed batch that occupied it, an adopted one stays readable under
 * the receipt that adopted it, and an uncertain one stays — taking back an address
 * that may belong to a recorded capture destroys bytes a receipt names, while
 * leaving an unowned address behind is only tidiness, so preservation wins when
 * the index cannot answer.
 */
internal enum class BlobAdoption {
    ADOPTED,
    UNOWNED,
    UNCERTAIN,
}

/**
 * The class is open for one reason: the commitment owns a window — between the
 * authorized record write and the delivery of its batch — that no timing can make
 * deterministic. A test subclass drives a failing record write, a failing removal
 * or an unreadable index through these seams, so the withdrawal law is decided by
 * call order, never by a sleep.
 */
open class RetainedCaptureStore(private val controlRoot: Path) : CapturedContentReadPort, CapturedContentStreamReadPort {

    override fun openStream(captureId: String): CapturedContentStreamResult {
        fun refused(refusal: CapturedContentRefusal) = CapturedContentStreamResult.Refused(refusal)
        if (!CAPTURE_ID.matches(captureId)) return refused(CapturedContentRefusal.UnknownCapture(captureId))
        return try {
            val located = findRecord(captureId)
                ?: return refused(CapturedContentRefusal.UnknownCapture(captureId))
            val record = parseRecord(readSmall(located.recordPath))
                ?: return refused(CapturedContentRefusal.Unreadable(captureId, "the capture record is malformed"))
            val blob = located.recordPath.parent.parent.resolve(record.sha256)
            val blobError = validateBlob(blob, located.retentionRoot)
            if (blobError != null) {
                return refused(CapturedContentRefusal.Unreadable(captureId, blobError))
            }
            val channel = FileChannel.open(blob, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            try {
                val stored = channel.size()
                if (stored != record.size) {
                    channel.close()
                    return refused(
                        CapturedContentRefusal.Unreadable(
                            captureId,
                            "the address holds $stored bytes, the capture names ${record.size}",
                        ),
                    )
                }
                CapturedContentStreamResult.Content(
                    captureId = captureId,
                    runId = record.runId,
                    stageName = record.stageName,
                    name = record.name,
                    sha256 = record.sha256,
                    sizeBytes = record.size,
                    stream = VerifiedRetainedInputStream(Channels.newInputStream(channel), record.size, record.sha256),
                )
            } catch (failure: Throwable) {
                try {
                    channel.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        } catch (e: IOException) {
            refused(CapturedContentRefusal.Unreadable(captureId, e.message ?: "unreadable"))
        } catch (e: UnsupportedOperationException) {
            refused(CapturedContentRefusal.Unreadable(captureId, "the file store cannot open without following links"))
        }
    }

    override fun open(captureId: String): CapturedContentResult {
        if (!CAPTURE_ID.matches(captureId)) return refused(CapturedContentRefusal.UnknownCapture(captureId))
        return try {
            val located = findRecord(captureId)
                ?: return refused(CapturedContentRefusal.UnknownCapture(captureId))
            val record = parseRecord(readSmall(located.recordPath))
                ?: return refused(CapturedContentRefusal.Unreadable(captureId, "the capture record is malformed"))
            readVerified(captureId, record, located.recordPath.parent.parent, located.retentionRoot)
        } catch (e: IOException) {
            refused(CapturedContentRefusal.Unreadable(captureId, e.message ?: "unreadable"))
        } catch (e: UnsupportedOperationException) {
            refused(CapturedContentRefusal.Unreadable(captureId, "the file store cannot open without following links"))
        }
    }

    /**
     * Records the capture identity next to the digest address the archive step secured.
     *
     * [blobDir] is the stage's `_blobs` directory and must sit inside this store's
     * control root: a zone outside the retention tree is refused instead of recorded.
     * The record is written to a temporary name and moved into place, so a reader
     * sees either the whole record or none. Throws [IOException] when the record
     * cannot be stored: a capture nobody can resolve by identity must not be reported as
     * archived.
     *
     * This write stands outside any batch: it takes no namespace lock and performs
     * no adoption check, so the batch commitment stays the only writer of committed
     * captures. Callers own the validity of the fields — the requires below — and the
     * ownership of the namespace they record into.
     */
    fun record(
        blobDir: Path,
        captureId: String,
        runId: String,
        stageName: String,
        name: String,
        sha256: String,
        size: Long,
    ) {
        require(CAPTURE_ID.matches(captureId)) { "capture identity '$captureId' is not a path-safe segment" }
        require(listOf(runId, stageName, name).none { '\n' in it || '\r' in it }) {
            "a capture record holds one line per field: no field may contain a line separator"
        }
        retentionRootFor(blobDir)
        val recordDir = recordDirFor(blobDir)
        writeRecordFile(recordDir, captureId, recordBody(runId, stageName, name, sha256, size))
    }

    /**
     * Writes one record file through a temporary name moved into place, so a reader
     * sees either the whole record or none.
     *
     * The seam exists so a test can fail the commitment at the record write —
     * the exact point a withdrawn batch must take back — deterministically, with
     * no file-store fault to arrange.
     */
    internal open fun writeRecordFile(recordDir: Path, captureId: String, body: ByteArray) {
        val staged = Files.createTempFile(recordDir, ".staged-", "-${UUID.randomUUID()}")
        try {
            Files.write(staged, body)
            val target = recordDir.resolve(captureId)
            try {
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(staged, target)
            }
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    /**
     * Removes one path the commitment no longer needs.
     *
     * The seam exists so a test can fail the take-back of a chosen path —
     * residue is a law, and the law needs a failure no permission change can
     * arrange deterministically.
     */
    internal open fun removePath(path: Path) {
        Files.deleteIfExists(path)
    }

    /**
     * The digest zone's record directory, created.
     *
     * The commitment writes the batch records here; the layout stays the store's
     * so a relocated control root keeps resolving.
     */
    internal fun recordDirFor(blobDir: Path): Path = Files.createDirectories(blobDir.resolve(RECORD_DIR))

    /**
     * The record body one entry commits.
     *
     * One line per field, header first: a reader that finds another shape refuses
     * the record instead of guessing.
     */
    internal fun recordBody(
        runId: String,
        stageName: String,
        name: String,
        sha256: String,
        size: Long,
    ): ByteArray =
        listOf(RECORD_HEADER, runId, stageName, name, sha256, size.toString())
            .joinToString("\n", postfix = "\n")
            .toByteArray(StandardCharsets.UTF_8)

    /**
     * The retention root the digest zone lives under.
     *
     * The zone must sit inside the control root, physically: a link planted at
     * the zone's position would otherwise commit bytes outside the store.
     */
    internal fun retentionRootFor(blobDir: Path): Path {
        val controlReal = controlRoot.toRealPath()
        val blobReal = blobDir.toRealPath()
        require(blobReal.startsWith(controlReal)) { "the digest zone resolves outside the control root" }
        return blobReal.parent.parent
    }

    /**
     * Whether any recorded capture names [sha256] as the identity of its bytes.
     *
     * The answer is about the RECORDS next to the digest addresses, never about the
     * workspace: a capture whose record names the digest adopted its address, so a
     * failed capture must not take that address back. A digest with no record behind
     * it belongs to nobody yet. An index that cannot be read is answered as adopted:
     * taking back an address that may belong to a recorded capture destroys bytes a
     * receipt names, while leaving an unowned address behind is only tidiness, so
     * preservation wins when the index cannot answer.
     */
    fun isReferenced(blobDir: Path, sha256: String): Boolean {
        return adoptionOf(blobDir, sha256) != BlobAdoption.UNOWNED
    }

    /**
     * How the record index answers the ownership of one digest address.
     *
     * The seam exists so a test can drive the unreadable index — the case the
     * commitment must answer with conservation — without arranging a file-store
     * fault. The production opener lists the record directory; the test opener
     * throws.
     */
    internal open fun adoptionOf(
        blobDir: Path,
        sha256: String,
        openRecords: (Path) -> DirectoryStream<Path> = { Files.newDirectoryStream(it) },
    ): BlobAdoption {
        if (!Sha256.isSha256Hex(sha256)) return BlobAdoption.UNOWNED
        val recordDir = blobDir.resolve(RECORD_DIR)
        if (!Files.isDirectory(recordDir, LinkOption.NOFOLLOW_LINKS)) return BlobAdoption.UNOWNED
        try {
            openRecords(recordDir).use { records ->
                for (candidate in records) {
                    if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) continue
                    val record = try {
                        parseRecord(readSmall(candidate))
                    } catch (_: IOException) {
                        // One entry the index cannot read may name the address this
                        // call is asking about: skipping it would take back bytes a
                        // recorded capture names, so uncertainty conserves.
                        return BlobAdoption.UNCERTAIN
                    } ?: continue
                    if (record.sha256 == sha256) return BlobAdoption.ADOPTED
                }
            }
        } catch (_: IOException) {
            return BlobAdoption.UNCERTAIN
        }
        return BlobAdoption.UNOWNED
    }

    private fun findRecord(captureId: String): LocatedRecord? {
        val artefacts = controlRoot.resolve(ARTEFACTS_DIR)
        if (!Files.isDirectory(artefacts, LinkOption.NOFOLLOW_LINKS)) return null
        val retentionRoot = artefacts.toRealPath()
        Files.newDirectoryStream(artefacts).use { runs ->
            for (run in runs) {
                if (!Files.isDirectory(run, LinkOption.NOFOLLOW_LINKS)) continue
                Files.newDirectoryStream(run).use { stages ->
                    for (stage in stages) {
                        if (!Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS)) continue
                        val blobZone = stage.resolve(BLOB_ZONE)
                        if (!Files.isDirectory(blobZone, LinkOption.NOFOLLOW_LINKS)) continue
                        val recordDir = blobZone.resolve(RECORD_DIR)
                        if (!Files.isDirectory(recordDir, LinkOption.NOFOLLOW_LINKS)) continue
                        val candidate = recordDir.resolve(captureId)
                        if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) &&
                            candidate.toRealPath().startsWith(retentionRoot)
                        ) {
                            return LocatedRecord(candidate, retentionRoot)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun validateBlob(blob: Path, retentionRoot: Path): String? {
        if (!Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) {
            return "the digest address holds no capture"
        }
        val attributes = Files.readAttributes(blob, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) {
            return "the digest address is not a regular file"
        }
        if (!blob.toRealPath().startsWith(retentionRoot)) {
            return "the digest address resolves outside the retention root"
        }
        return null
    }

    private fun readVerified(
        captureId: String,
        record: Record,
        blobZone: Path,
        retentionRoot: Path,
    ): CapturedContentResult {
        val blob = blobZone.resolve(record.sha256)
        validateBlob(blob, retentionRoot)?.let {
            return refused(CapturedContentRefusal.Unreadable(captureId, it))
        }
        if (record.size > CapturedContentReadPort.MAX_READ_BACK_BYTES) {
            return refused(
                CapturedContentRefusal.Unreadable(
                    captureId,
                    "the capture names ${record.size} bytes, over the read-back ceiling of " +
                        "${CapturedContentReadPort.MAX_READ_BACK_BYTES}",
                ),
            )
        }
        val bytes = FileChannel.open(blob, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val stored = channel.size()
            if (stored != record.size) {
                return refused(
                    CapturedContentRefusal.Unreadable(
                        captureId,
                        "the address holds $stored bytes, the capture names ${record.size}",
                    ),
                )
            }
            val buffer = ByteBuffer.allocate(record.size.toInt())
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    return refused(
                        CapturedContentRefusal.Unreadable(captureId, "the address yielded fewer bytes than recorded"),
                    )
                }
            }
            if (channel.read(ByteBuffer.allocate(1)) > 0) {
                return refused(CapturedContentRefusal.Unreadable(captureId, "the address grew beyond the recorded size"))
            }
            buffer.array()
        }
        val actual = Sha256.ofBytes(bytes)
        if (actual != record.sha256) {
            return refused(CapturedContentRefusal.Diverged(captureId, record.sha256, actual))
        }
        return CapturedContentResult.Content(
            captureId = captureId,
            runId = record.runId,
            stageName = record.stageName,
            name = record.name,
            sha256 = record.sha256,
            bytes = bytes,
        )
    }

    private fun readSmall(path: Path): String {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw IOException("the capture record is not a regular file")
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size > MAX_RECORD_BYTES) throw IOException("the capture record exceeds $MAX_RECORD_BYTES bytes")
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) break
            }
            String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8)
        }
    }

    private fun parseRecord(text: String): Record? {
        val lines = text.split("\n").dropLastWhile { it.isEmpty() }
        if (lines.size != 6 || lines[0] != RECORD_HEADER) return null
        val size = lines[5].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        if (!Sha256.isSha256Hex(lines[4])) return null
        return Record(runId = lines[1], stageName = lines[2], name = lines[3], sha256 = lines[4], size = size)
    }

    private fun refused(refusal: CapturedContentRefusal): CapturedContentResult =
        CapturedContentResult.Refused(refusal)

    private class LocatedRecord(val recordPath: Path, val retentionRoot: Path)

    private class Record(
        val runId: String,
        val stageName: String,
        val name: String,
        val sha256: String,
        val size: Long,
    )

    private companion object {
        const val ARTEFACTS_DIR = "artefacts"
        const val BLOB_ZONE = "_blobs"
        const val RECORD_DIR = "captures"
        const val RECORD_HEADER = "pipelinek-capture-record-1"
        const val MAX_RECORD_BYTES = 65_536L
        val CAPTURE_ID = Regex("^[A-Za-z0-9-]{1,128}$")
    }
}
