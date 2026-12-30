package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** The chunk one bounded copy moves per read while it charges the ceilings. */
internal const val COPY_BUFFER_BYTES = 8 * 1024

/**
 * The bytes one bounded copy retained, and their digest.
 *
 * The digest is computed over the exact bytes the copy wrote — never over a second read
 * of the source — so the receipt minted from it names the retained bytes by construction.
 */
internal data class BoundedCopy(val size: Long, val sha256: String)

/**
 * Removes a partial copy, attaching a removal that fails to [cause] instead of
 * replacing it: the failure that stopped the copy stays the one the caller reads.
 */
internal fun discardPartialCopy(path: Path, cause: Throwable) {
    try {
        Files.deleteIfExists(path)
    } catch (cleanupFailure: Exception) {
        cause.addSuppressed(cleanupFailure)
    }
}

/**
 * Copies bounded by the ceilings it charges while it retains.
 *
 * The copier counts input bytes and knows nothing of archives, visible names or
 * events: it charges the per-file ceiling ([fileCap]) and the remaining total
 * ([totalRemaining], reported against [totalMax]) chunk by chunk, BEFORE each chunk
 * lands, so the byte that would cross a ceiling is never retained and the partial
 * copy is removed before the refusal leaves. The digest covers exactly the bytes
 * written. Whether a refusal withdraws a whole batch and what it reports is the
 * consumer's decision, not the copier's.
 */
internal object BoundedCopier {

    /**
     * Copies [source] to [dest], consuming the ceilings while it retains.
     *
     * The partial [dest] is removed before any failure leaves, so out-of-budget or
     * unread bytes are never retained anywhere. The returned identity covers exactly
     * the bytes written.
     */
    fun copyBounded(
        source: Path,
        dest: Path,
        fileCap: Long,
        totalMax: Long,
        totalRemaining: Long,
        relativePath: String,
    ): BoundedCopy {
        try {
            Files.newInputStream(source).use { input ->
                return copyStreamBounded(input, dest, fileCap, totalMax, totalRemaining, relativePath)
            }
        } catch (failure: Exception) {
            discardPartialCopy(dest, failure)
            throw failure
        }
    }

    /**
     * The loop [copyBounded] charges per chunk, fed by any stream.
     *
     * The seam exists so the law it closes needs no race to be exercised: a stream that
     * keeps yielding past a ceiling — what a source grown mid-read looks like to the
     * copy — is refused at the crossing chunk here, deterministically, with small data.
     * A refusal removes the partial [dest] before it leaves, so out-of-budget bytes are
     * never retained anywhere.
     */
    fun copyStreamBounded(
        input: InputStream,
        dest: Path,
        fileCap: Long,
        totalMax: Long,
        totalRemaining: Long,
        relativePath: String,
    ): BoundedCopy {
        val digest = Sha256.newDigest()
        var count = 0L
        try {
            Files.newOutputStream(
                dest,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { output ->
                val chunk = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    if (count + read > fileCap) {
                        throw ArchiveBudgetRefusal(
                            "copying '$relativePath' reads past the ceiling of $fileCap bytes " +
                                "per file; refusing to retain it",
                        )
                    }
                    if (count + read > totalRemaining) {
                        throw ArchiveBudgetRefusal(
                            "copying '$relativePath' would take the capture past the ceiling of " +
                                "$totalMax bytes; refusing to retain it",
                        )
                    }
                    output.write(chunk, 0, read)
                    digest.update(chunk, 0, read)
                    count += read
                }
            }
        } catch (failure: Exception) {
            discardPartialCopy(dest, failure)
            throw failure
        }
        return BoundedCopy(size = count, sha256 = Sha256.finish(digest))
    }
}
