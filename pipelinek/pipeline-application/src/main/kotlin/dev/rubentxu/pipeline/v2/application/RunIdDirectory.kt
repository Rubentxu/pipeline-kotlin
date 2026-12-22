package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.RunId
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

sealed interface StoredRunId {
    /**
     * @param legacyFormat whether the record is a one-line legacy record (run id only,
     * no correlation line). Such a record predates the correlation AND the run-inputs
     * carrier, so its run provably carries no recorded parameters; a two-line record
     * proves no such thing and its run may have had a record that was lost.
     */
    data class Found(
        val runId: RunId,
        val correlationId: CorrelationId? = null,
        val legacyFormat: Boolean = false,
    ) : StoredRunId
    data object Missing : StoredRunId
}

/**
 * Persistent mapping from a pipeline [DefinitionId] to the [RunId] of its
 * Most recent invocation and, since, the [CorrelationId]
 * that the invoker supplied.
 * ## Storage format
 * Each file is two lines:
 * ```
 * <runId.value>
 * <correlationId.value>     # optional; absent for legacy records
 * ```
 * The format is line-based, not JSON, because the file is read by other
 * tools (the `--resume` path, the `pipeline observe` join, the
 * `RunIdDirectory`-based correlation reattachment) and a two-line text
 * file is robust to hand-fix and grep.
 * Legacy records (one line, runId only) are accepted; their
 * correlationId is `null`.
 *
 * ## The name of the record
 * The file that holds the record of a definition is named after the definition
 * itself. So the name may only carry what survives every filesystem's folding:
 * an identity that cannot carry such a name is refused where the name is
 * decided, not folded onto a neighbour's record.
*/
class RunIdDirectory(private val root: Path) {

    /**
     * Records [runId] as the latest invocation of [definitionId],
     * replacing any previous record. Optionally records the
     * [correlationId] supplied by the external invoker.
     * @throws IllegalArgumentException if the definition id cannot name the
     *         durable record — see [fileNameFor] for what a name may carry.
     * @throws java.io.UncheckedIOException if the directory or file cannot
     *         be written.
*/
    fun record(
        definitionId: DefinitionId,
        runId: RunId,
        correlationId: CorrelationId? = null,
    ) {
        // Fix: write-to-temp + atomic rename replaces the previous `Files.writeString`
        // which was a non-atomic truncate-then-write that could leave the file partially written
        // if the process died mid-write. After the atomic rename, the file is either the prior value
        // or the new one — never a partial value. Atomic move on POSIX is rename(2); on Windows
        // the existing file is replaced when ATOMIC_MOVE is requested.
        // The temp filename MUST be unique per call: a fixed "<target>.tmp" collides when two
        // concurrent callers share the same definition (each writes to the same temp, then races
        // to move). A monotonic counter plus the thread id makes collisions impossible without
        // needing fs-level locks.
        // The name is decided BEFORE the directory is created: an identity that cannot
        // name the record leaves no durable location behind, not even an empty one.
        val target = root.resolve(fileNameFor(definitionId))
        var temp: Path? = null
        try {
            Files.createDirectories(root)
            val created = Files.createTempFile(root, ".${target.fileName}.", ".tmp")
            temp = created
            val payload = buildString {
                appendLine(runId.value)
                if (correlationId != null) {
                    appendLine(correlationId.value)
                }
            }
            Files.writeString(created, payload)
            Files.move(created, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: IOException) {
            // The refusal of the filesystem is the cause, never the answer: what
            // the caller catches is the exception this contract documents. The
            // temporary is removed on the way out, and a cleanup failure does
            // not mask the refusal that brought us here.
            temp?.let { runCatching { Files.deleteIfExists(it) } }
            throw UncheckedIOException("the durable run record $target could not be written", failure)
        } catch (t: Throwable) {
            temp?.let { runCatching { Files.deleteIfExists(it) } }
            throw t
        }
    }

    /**
     * Returns the [RunId] of the most recent invocation of [definitionId].
     * @throws IllegalArgumentException when no run has been recorded for
     *         the definition, or when the recorded value is blank — both
     *         make `--resume` impossible and must not silently start a
     *         fresh run.
*/
    fun lastRunId(definitionId: DefinitionId): RunId {
        return when (val stored = findLastRunId(definitionId)) {
            is StoredRunId.Found -> stored.runId
            StoredRunId.Missing -> throw IllegalArgumentException(
                "No prior run recorded for this pipeline definition; " +
                    "--resume requires a previous run executed with the same --db/--control-root"
            )
        }
    }

    fun findLastRunId(definitionId: DefinitionId): StoredRunId {
        val file = root.resolve(fileNameFor(definitionId))
        if (!Files.isRegularFile(file)) {
            return StoredRunId.Missing
        }
        val lines = Files.readAllLines(file)
        val recordedRunId = lines.getOrNull(0)?.trim().orEmpty()
        if (recordedRunId.isBlank()) {
            throw IllegalArgumentException(
                "Recorded run id for this pipeline definition is blank; " +
                    "delete the corrupted record $file or run without --resume"
            )
        }
        val recordedCorrelation = lines.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        // Exactly one line is the legacy record; exactly two, with content on the
        // second, is the modern one. Anything else — a blank correlation line, a
        // third line — is an ambiguous durable entry and is refused instead of
        // being read as the legacy identity it does not provably carry.
        require(lines.size == 1 || (lines.size == 2 && recordedCorrelation != null)) {
            "The durable run record $file has neither a legacy identity nor a valid correlation line."
        }
        return StoredRunId.Found(
            runId = RunId(recordedRunId),
            correlationId = recordedCorrelation?.let { CorrelationId(it) },
            legacyFormat = lines.size == 1,
        )
    }

    /**
     * The durable name of the record of [definitionId]: the identity itself, or
     * nothing.
     *
     * The record of a definition lives in a file whose name IS the definition
     * identity, exactly as the lease of a run lives in a file whose name is the
     * run identity. A name that could depend on the filesystem's case
     * distinction would therefore let two definitions share one record, and
     * `--resume` would read the record of the other one without any sign that
     * they were not the definition it asked for.
     *
     * So the name may only carry what survives every filesystem's folding: the
     * ASCII lowercase, the digits, and the three characters that carry no
     * meaning of their own inside a path segment. An identity outside that
     * alphabet is refused here, at the border, rather than folded onto a
     * neighbour's record.
     */
    private fun fileNameFor(definitionId: DefinitionId): String {
        val value = definitionId.value
        require(value.matches(DURABLE_NAME)) {
            "DefinitionId value '$value' cannot name the durable last-run record: " +
                "a durable name is ASCII lowercase and carries no path separator"
        }
        return value
    }

    private companion object {
        /**
         * The characters a durable name may carry.
         *
         * ASCII lowercase only, for the reason [fileNameFor] states: a name
         * carrying an uppercase letter names the SAME location as its lowercase
         * twin on a volume that folds case — APFS by default, exFAT — and the
         * durable name IS the identity here.
         */
        val DURABLE_NAME = Regex("""[a-z0-9._-]+""")
    }
}
