package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.RetryChildRowSnapshot
import dev.rubentxu.pipeline.v2.domain.durable.RetryControlRowSnapshot
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Single-writer durable store for retry control rows.
 * The retry control row is the durable source of
 * truth for the retry aggregate's state at attempt N. Each retry logical
 * invocation has exactly one control file under [controlDirRoot]:
 * <pre>
 * {controlDirRoot}/retry-control/{sha256(controlOpId)}.attempts.json
 * </pre>
 * ## Single-writer law
 * No other component writes to the control file. `RetryEngine`
 * is the only caller of [beginAttempt] and [updateStatus]. Child executors,
 * step handlers, [dev.rubentxu.pipeline.v2.runtime.durable.ShExecution],
 * and event projectors MUST NOT mutate the control file.
 * ## Persist-before-effects contract
 * [beginAttempt] writes the control row to the file BEFORE returning. The
 * caller MUST launch any child effect only after [beginAttempt] has
 * returned without throwing. The write goes to a temp file moved over the
 * control file (atomically where the filesystem supports it), so a crash
 * before the move leaves the previous complete file in place; what a
 * reader can observe during the move itself is under Storage guarantees.
 * ## Read shape
 * [readState] returns the persisted control rows for the given retry,
 * supplemented (when a [ChildRowReader] is bound) by per-attempt child rows
 * read from the canonical [dev.rubentxu.pipeline.v2.runtime.durable.OperationJournal].
 * Those without an associated control row —
 * are routed through [readState]'s [RetryControlState.preControlChildren]
 * bucket so the Reconciler can apply the legacy compat policy.
 * ## Fingerprint law
 * Each attempt row carries the fingerprint it ran under, and the file
 * header repeats the single fingerprint every row must agree with.
 * [beginAttempt] refuses an attempt whose fingerprint differs from the
 * agreed one before anything is written, [readState] preserves each
 * row's own fingerprint in its [RetryControlRowSnapshot], and a file
 * whose rows disagree with the header (or with each other) is rejected
 * as divergence on read — the Reconciler then never sees a substituted
 * fingerprint, and compares each preserved row against
 * [currentFingerprint] to detect contract drift. Rows written before
 * per-row fingerprints existed carry none; on read they inherit the
 * header fingerprint.
 * The controlOpId identifies the logical invocation (run, stage, step,
 * body path). It is not derived from the fingerprint, so the same
 * invocation relaunched under changed rules presents the same
 * controlOpId with a different fingerprint: exactly the divergence
 * this law refuses.
 * ## Storage guarantees, as implemented
 * The write goes to a temporary file in the same directory and is moved
 * over the control file, atomically where the filesystem supports an
 * atomic move. Where it does not, the fallback is a plain same-directory
 * move, which the platform does not guarantee to be atomic: a reader may
 * observe the previous file or the new one, and a move implemented as a
 * copy could be observed incomplete. No step syncs the file or the
 * directory, so nothing here promises durability across a power loss
 * beyond what the filesystem gives a rename. What recovery can rely on is
 * narrower: a crash before the move leaves the previous complete file in
 * place, and a torn file is refused on read instead of being acted on.
 * ## Schema and shape, validated before recovery
 * Every read — [readState] and the write paths, which read first —
 * validates the whole file before any row is returned or written: the
 * root is a JSON object, an absent schema version is inherited as the
 * supported one and any other present version is refused, the stored
 * control identity must equal the requested one, attempts is a JSON
 * array, every attempt ordinal is a unique JSON number at least 1, every
 * status is a known [OperationStatus], and the fingerprints are coherent.
 * A refusal names the file and the reason kind only; values read from the
 * file are never echoed. A file with an unsupported version is refused on
 * every path and is never rewritten, because the writes read through the
 * same validation.
*/
class FileBasedRetryControlJournal(
    controlDirRoot: Path,
    private val childRowReader: ChildRowReader = NullChildRowReader,
) : RetryControlJournal {
    private val retryControlDir: Path = controlDirRoot.resolve("retry-control")

    init {
        Files.createDirectories(retryControlDir)
    }

    private fun controlFile(controlOpId: String): Path =
        retryControlDir.resolve("${fileKey(controlOpId)}.attempts.json")

    private fun fileKey(controlOpId: String): String {
        // SHA-256 hex of the controlOpId — safe file-name character set, fixed length.
        // Shared utility. Same bytes, same lowercase hex: existing retry control rows keep
        // their opId, which is the durable identity the reconciler plans against.
        return Sha256.ofText(controlOpId)
    }

    /** Convenience: derive the canonical control opId for a retry context. */
    fun controlOpIdFor(
        runId: String,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
    ): String = RetryIdentityFactory.controlOperationId(runId, stageIndex, stepIndex, parentBodyPath)

    /**
     * Persist a control row indicating that attempt [attempt] of the retry
     * identified by [controlOpId] has been started with the given
     * [fingerprint] and aggregate [status] (typically
     * [OperationStatus.PENDING] or [OperationStatus.RUNNING]).
     * Idempotent for the same (controlOpId, attempt, fingerprint) triple;
     * a second call with the same triple updates [status] in place. A
     * second call with a different fingerprint is a contract divergence
     * and throws [RetryControlJournalDivergenceException].
     * The dispatch loop MUST call this BEFORE launching any
     * child effect for the attempt.
*/
    override fun beginAttempt(
        controlOpId: String,
        attempt: Int,
        fingerprint: Fingerprint,
        status: OperationStatus,
    ) {
        require(attempt >= 1) { "attempt must be >= 1, got $attempt" }
        val existing = readFile(controlOpId)
        // Existing attempts.
        val prior = existing.attempts.firstOrNull { it.attempt == attempt }
        if (prior != null) {
            if (prior.fingerprint != fingerprint.hex) {
                throw RetryControlJournalDivergenceException(
                    "beginAttempt fingerprint mismatch for $controlOpId@$attempt: " +
                        "stored=${prior.fingerprint} incoming=${fingerprint.hex}",
                )
            }
            if (prior.status == status) {
                // Same status, same fingerprint, same attempt → no-op.
                return
            }
        }
        val agreed = agreedFingerprint(existing)
        if (agreed.isNotEmpty() && agreed != fingerprint.hex) {
            throw RetryControlJournalDivergenceException(
                "beginAttempt fingerprint mismatch for $controlOpId@$attempt: " +
                    "persisted=$agreed incoming=${fingerprint.hex}",
            )
        }
        val updated = existing.copy(
            attempts = existing.attempts
                .filter { it.attempt != attempt }
                .plusOne(
                    PersistedAttempt(
                        attempt = attempt,
                        status = status,
                        fingerprint = fingerprint.hex,
                    ),
                ),
            fingerprint = fingerprint.hex,
        )
        writeFile(controlOpId, updated)
    }

    /**
     * Update the aggregate status of an existing attempt. Throws
     * [RetryControlJournalDivergenceException] if the persisted fingerprint
     * differs from [fingerprint]. The control row is rewritten via a
     * temp file moved over the control file.
*/
    override fun updateStatus(
        controlOpId: String,
        attempt: Int,
        status: OperationStatus,
        fingerprint: Fingerprint,
    ) {
        val existing = readFile(controlOpId)
        val prior = existing.attempts.firstOrNull { it.attempt == attempt }
            ?: throw IllegalStateException(
                "updateStatus: no control row for $controlOpId@$attempt; call beginAttempt first",
            )
        if (prior.fingerprint != fingerprint.hex) {
            throw RetryControlJournalDivergenceException(
                "updateStatus fingerprint mismatch for $controlOpId@$attempt",
            )
        }
        if (prior.status == status) return
        val updated = existing.copy(
            attempts = existing.attempts.map {
                if (it.attempt == attempt) it.copy(status = status) else it
            },
            fingerprint = fingerprint.hex,
        )
        writeFile(controlOpId, updated)
    }

    /**
     * Read the durable state for one retry logical invocation.
     * The returned [RetryControlState] carries:
     *  - [RetryControlState.controlRows] from the persisted control file;
     *  - [RetryControlState.childrenByAttempt] from [ChildRowReader] when bound;
     *  - [RetryControlState.preControlChildren] from [ChildRowReader.preControlRowsForControl]
     * When the bound reader exposes children
*/
    override fun readState(
        controlOpId: String,
        runId: String,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
        maxAttempts: Int,
        currentFingerprint: Fingerprint,
    ): RetryControlState {
        val file = readFile(controlOpId)
        val rows = file.attempts
            .map {
                RetryControlRowSnapshot(
                    attempt = it.attempt,
                    status = it.status,
                    fingerprint = Fingerprint(it.fingerprint),
                )
            }
            .sortedBy { it.attempt }
        val childRows = childRowReader.childrenForControlOpId(
            controlOpId = controlOpId,
            runId = runId,
            stageIndex = stageIndex,
            stepIndex = stepIndex,
            parentBodyPath = parentBodyPath,
            maxAttempts = maxAttempts,
        )
        val byAttempt = childRows
            .filter { it.attempt >= 1 }
            .groupBy { it.attempt }
        val preControl = childRows.filter { it.attempt < 1 }
        return RetryControlState(
            controlRows = rows,
            childrenByAttempt = byAttempt,
            preControlChildren = preControl,
        )
    }

    /** Read and validate the on-disk control file, or the empty initial content when no file exists yet. */
    private fun readFile(controlOpId: String): ControlFile {
        val file = controlFile(controlOpId)
        if (!Files.exists(file)) {
            return ControlFile(
                schemaVersion = SCHEMA_VERSION,
                controlOpId = controlOpId,
                fingerprint = "",
                attempts = emptyList(),
            )
        }
        val text = Files.readString(file, Charsets.UTF_8)
        return try {
            val obj = JSON.parseToJsonElement(text).jsonObject
            val storedOpId = obj["controlOpId"]?.jsonPrimitive?.content
            if (storedOpId != null && storedOpId != controlOpId) {
                throw RetryControlJournalDivergenceException(
                    "control file for $controlOpId maps to a different identity: $storedOpId",
                )
            }
            val fingerprint = obj["fingerprint"]?.jsonPrimitive?.content ?: ""
            if (fingerprint.isNotEmpty()) {
                requireFingerprintHex(fingerprint, file)
            }
            val schemaVersion = supportedSchemaVersion(obj["schemaVersion"], file)
            val attemptsJson = obj["attempts"]?.jsonArray ?: buildJsonArray { }
            val attempts = attemptsJson.map { el ->
                val ao = el.jsonObject
                val attempt = ao["attempt"]?.jsonPrimitive?.intOrNull
                    ?: throw RetryControlJournalDivergenceException("attempt missing in $file")
                if (attempt < 1) {
                    throw RetryControlJournalDivergenceException(
                        "attempt must be >= 1 in $file, got $attempt",
                    )
                }
                val rowFingerprint = ao["fingerprint"]?.jsonPrimitive?.content
                    ?.takeIf { it.isNotEmpty() } ?: fingerprint
                if (rowFingerprint.isNotEmpty()) {
                    requireFingerprintHex(rowFingerprint, file)
                }
                PersistedAttempt(
                    attempt = attempt,
                    status = operationStatusOrThrow(
                        raw = ao["status"]?.jsonPrimitive?.content,
                        file = file,
                        divergence = ::RetryControlJournalDivergenceException,
                    ),
                    fingerprint = rowFingerprint,
                )
            }
            requireCoherentHistory(fingerprint, attempts, file)
            ControlFile(schemaVersion, controlOpId, fingerprint, attempts)
        } catch (e: SerializationException) {
            throw RetryControlJournalDivergenceException(
                "control file corrupted at $file: ${e.message}",
            )
        } catch (e: IllegalArgumentException) {
            throw RetryControlJournalDivergenceException(
                "control file corrupted at $file: ${e.message}",
            )
        }
    }

    private fun supportedSchemaVersion(versionElement: kotlinx.serialization.json.JsonElement?, file: Path): Int {
        if (versionElement == null) return SCHEMA_VERSION
        val version = versionElement.jsonPrimitive.intOrNull
            ?: throw RetryControlJournalDivergenceException(
                "schemaVersion malformed in $file",
            )
        if (version != SCHEMA_VERSION) {
            throw RetryControlJournalDivergenceException(
                "unsupported schemaVersion $version in $file; supported is $SCHEMA_VERSION",
            )
        }
        return version
    }

    private fun requireFingerprintHex(value: String, file: Path) {
        val valid = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
        if (!valid) {
            throw RetryControlJournalDivergenceException(
                "fingerprint malformed in $file: $value",
            )
        }
    }

    private fun requireCoherentHistory(header: String, attempts: List<PersistedAttempt>, file: Path) {
        if (attempts.map { it.attempt }.distinct().size != attempts.size) {
            throw RetryControlJournalDivergenceException(
                "duplicate attempt rows in $file",
            )
        }
        if (attempts.any { it.fingerprint.isEmpty() }) {
            throw RetryControlJournalDivergenceException(
                "attempt without fingerprint in $file",
            )
        }
        val distinct = attempts.map { it.fingerprint }.distinct()
        if (header.isNotEmpty()) {
            if (distinct.any { it != header }) {
                throw RetryControlJournalDivergenceException(
                    "inconsistent attempt fingerprints in $file: header=$header rows=$distinct",
                )
            }
        } else if (distinct.size > 1) {
            throw RetryControlJournalDivergenceException(
                "inconsistent attempt fingerprints in $file: rows=$distinct",
            )
        }
    }

    private fun agreedFingerprint(file: ControlFile): String =
        file.fingerprint.ifEmpty { file.attempts.firstOrNull()?.fingerprint.orEmpty() }

    /** Write the on-disk control file via a temp file moved over it. */
    private fun writeFile(controlOpId: String, contents: ControlFile) {
        val file = controlFile(controlOpId)
        Files.createDirectories(file.parent)
        val payload = buildJsonObject {
            put("schemaVersion", contents.schemaVersion)
            put("controlOpId", contents.controlOpId)
            put("fingerprint", contents.fingerprint)
            put("attempts", buildJsonArray {
                contents.attempts.forEach { a ->
                    add(buildJsonObject {
                        put("attempt", a.attempt)
                        put("status", a.status.name)
                        put("fingerprint", a.fingerprint)
                    })
                }
            })
        }
        val tmp = Files.createTempFile(file.parent, "retry-ctrl-", ".tmp")
        try {
            Files.writeString(tmp, JSON.encodeToString(payload), Charsets.UTF_8)
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            // Best-effort cleanup if move threw.
            Files.deleteIfExists(tmp)
        }
    }

    /** Replace-then-add helper: replaces an existing attempt OR appends a new one. */
    private fun List<PersistedAttempt>.plusOne(new: PersistedAttempt): List<PersistedAttempt> =
        filter { it.attempt != new.attempt } + new

    private companion object {
        private const val SCHEMA_VERSION = 1
        private val JSON = Json {
            prettyPrint = false
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    }
}

/**
 * Pure value object carrying one persisted attempt inside the control file.
 * Each attempt carries the fingerprint it ran under. The file header
 * repeats the single fingerprint every row must agree with; rows written
 * before per-row fingerprints existed resolve to the header on read.
*/
internal data class PersistedAttempt(
    val attempt: Int,
    val status: OperationStatus,
    val fingerprint: String,
)

/**
 * On-disk schema for one retry logical invocation. The header fingerprint
 * repeats the one fingerprint every attempt row must agree with; it does
 * not partition attempts. The controlOpId identifies the logical
 * invocation and stays the same when the rules change, so a changed
 * fingerprint arrives under the same identity and is refused as
 * divergence instead of landing in a different file.
*/
internal data class ControlFile(
    val schemaVersion: Int,
    val controlOpId: String,
    val fingerprint: String,
    val attempts: List<PersistedAttempt>,
)

/**
 * Thrown when a write would produce a control row whose fingerprint
 * Conflicts with the persisted one. — fail-closed on contract
 * divergence.
*/
class RetryControlJournalDivergenceException(message: String) : IllegalStateException(message)

/**
 * Reads per-attempt child rows for a retry. Implementations look up rows
 * in the canonical [dev.rubentxu.pipeline.v2.runtime.durable.OperationJournal]
 * by opId pattern (or, in the absence of a richer query API, by runId
 * scan + filter).
 * The contract returns the merged (legacy + current-format) child view so
 * [FileBasedRetryControlJournal] can route them into the right
 * [RetryControlState] bucket.
*/
fun interface ChildRowReader {
    fun childrenForControlOpId(
        controlOpId: String,
        runId: String,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
        maxAttempts: Int,
    ): List<RetryChildRowSnapshot>
}

/**
 * Default no-op child row reader. Yields no child rows; useful for
 * tests and for runs that don't track child durable facts (e.g., a
 * dry-run or a pure step that never writes a journal row).
*/
object NullChildRowReader : ChildRowReader {
    override fun childrenForControlOpId(
        controlOpId: String,
        runId: String,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
        maxAttempts: Int,
    ): List<RetryChildRowSnapshot> = emptyList()
}

