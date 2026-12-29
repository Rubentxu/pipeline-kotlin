package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilControlRowSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Single-writer durable store for waitUntil control rows.
 * Mirrors [FileBasedRetryControlJournal] but for the waitUntil
 * predicate polling loop. File at `{controlDirRoot}/wait-until-control/{sha256(controlOpId)}.attempts.json`.
 * ## Single-writer law
 * No other component writes to the control file. `WaitUntilEngine` is the
 * only caller of [beginAttempt] and
 * [updateStatus].
 * ## Persist-before-effects contract
 * [beginAttempt] writes the control row to the file BEFORE returning. The caller
 * MUST launch any predicate body effect only after [beginAttempt] has returned.
 * ## Fingerprint law
 * Each attempt row carries the fingerprint it ran under, and the file header
 * repeats the single fingerprint every row must agree with. [beginAttempt]
 * refuses an attempt whose fingerprint differs from the agreed one before
 * anything is written, [readState] preserves each row's own fingerprint, and
 * a file whose rows disagree with the header (or with each other) is
 * rejected as divergence on read — recovery never dispatches against a
 * substituted fingerprint. Rows written before per-row fingerprints existed
 * carry none; on read they inherit the header fingerprint.
 * The controlOpId identifies the logical invocation (run, stage, step, body
 * path). It is not derived from the fingerprint, so the same invocation
 * relaunched under changed rules presents the same controlOpId with a
 * different fingerprint: exactly the divergence this law refuses.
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
 * status is a known [OperationStatus], every backoff is a JSON number at
 * least 0, and the fingerprints are coherent. A refusal names the file
 * and the reason kind only; values read from the file are never echoed.
 * A file with an unsupported version is refused on every path and is
 * never rewritten, because the writes read through the same validation.
*/
class FileBasedWaitUntilControlJournal(
    controlDirRoot: Path,
) : WaitUntilControlJournal {
    private val waitUntilControlDir: Path = controlDirRoot.resolve("wait-until-control")

    init {
        Files.createDirectories(waitUntilControlDir)
    }

    private fun controlFile(controlOpId: String): Path =
        waitUntilControlDir.resolve("${fileKey(controlOpId)}.attempts.json")

    private fun fileKey(controlOpId: String): String {
        // Shared utility. Same bytes, same lowercase hex: existing waitUntil control rows
        // keep their opId.
        return Sha256.ofText(controlOpId)
    }

    override fun beginAttempt(
        controlOpId: String,
        attempt: Int,
        currentBackoffMs: Long,
        fingerprint: Fingerprint,
        status: OperationStatus,
    ) {
        require(attempt >= 1) { "attempt must be >= 1, got $attempt" }
        val existing = readFile(controlOpId)
        val prior = existing.attempts.firstOrNull { it.attempt == attempt }
        if (prior != null) {
            if (prior.fingerprint != fingerprint.hex) {
                throw WaitUntilControlJournalDivergenceException(
                    "beginAttempt fingerprint mismatch for $controlOpId@$attempt: " +
                        "stored=${prior.fingerprint} incoming=${fingerprint.hex}",
                )
            }
            if (prior.status == status) {
                return // Idempotent.
            }
        }
        val agreed = agreedFingerprint(existing)
        if (agreed.isNotEmpty() && agreed != fingerprint.hex) {
            throw WaitUntilControlJournalDivergenceException(
                "beginAttempt fingerprint mismatch for $controlOpId@$attempt: " +
                    "persisted=$agreed incoming=${fingerprint.hex}",
            )
        }
        val updated = existing.copy(
            attempts = existing.attempts
                .filter { it.attempt != attempt }
                .plusOne(
                    PersistedWaitUntilAttempt(
                        attempt = attempt,
                        status = status,
                        currentBackoffMs = currentBackoffMs,
                        fingerprint = fingerprint.hex,
                    ),
                ),
            fingerprint = fingerprint.hex,
        )
        writeFile(controlOpId, updated)
    }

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
            throw WaitUntilControlJournalDivergenceException(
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

    override fun readState(
        controlOpId: String,
        initialRecurrencePeriodMs: Long,
        maxBackoffMs: Long,
        currentFingerprint: Fingerprint,
    ): WaitUntilControlState {
        val file = readFile(controlOpId)
        val rows = file.attempts
            .map {
                WaitUntilControlRowSnapshot(
                    attempt = it.attempt,
                    status = it.status,
                    currentBackoffMs = it.currentBackoffMs,
                    fingerprint = Fingerprint(it.fingerprint),
                )
            }
            .sortedBy { it.attempt }
        return WaitUntilControlState(
            controlRows = rows,
        )
    }

    private fun readFile(controlOpId: String): WaitUntilControlFile {
        val file = controlFile(controlOpId)
        if (!Files.exists(file)) {
            return WaitUntilControlFile(
                schemaVersion = WaitUntilControlJournal.SCHEMA_VERSION,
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
                throw WaitUntilControlJournalDivergenceException(
                    "control file for $controlOpId maps to a different identity: $storedOpId",
                )
            }
            val schemaVersion = supportedSchemaVersion(obj["schemaVersion"], file)
            val fingerprint = obj["fingerprint"]?.jsonPrimitive?.content ?: ""
            if (fingerprint.isNotEmpty()) {
                requireFingerprintHex(fingerprint, file)
            }
            val attemptsJson = obj["attempts"]?.jsonArray ?: buildJsonArray { }
            val attempts = attemptsJson.map { el ->
                val ao = el.jsonObject
                val attempt = ao["attempt"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: throw WaitUntilControlJournalDivergenceException("attempt missing in $file")
                if (attempt < 1) {
                    throw WaitUntilControlJournalDivergenceException(
                        "attempt must be >= 1 in $file, got $attempt",
                    )
                }
                val rowFingerprint = ao["fingerprint"]?.jsonPrimitive?.content
                    ?.takeIf { it.isNotEmpty() } ?: fingerprint
                if (rowFingerprint.isNotEmpty()) {
                    requireFingerprintHex(rowFingerprint, file)
                }
                PersistedWaitUntilAttempt(
                    attempt = attempt,
                    status = operationStatusOrThrow(
                        raw = ao["status"]?.jsonPrimitive?.content,
                        file = file,
                        divergence = ::WaitUntilControlJournalDivergenceException,
                    ),
                    currentBackoffMs = ao["currentBackoffMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                    fingerprint = rowFingerprint,
                )
            }
            requireCoherentHistory(fingerprint, attempts, file)
            WaitUntilControlFile(schemaVersion, controlOpId, fingerprint, attempts)
        } catch (e: SerializationException) {
            throw WaitUntilControlJournalDivergenceException(
                "control file corrupted at $file: ${e.message}",
            )
        } catch (e: IllegalArgumentException) {
            throw WaitUntilControlJournalDivergenceException(
                "control file corrupted at $file: ${e.message}",
            )
        }
    }

    private fun supportedSchemaVersion(versionElement: kotlinx.serialization.json.JsonElement?, file: Path): Int {
        if (versionElement == null) return WaitUntilControlJournal.SCHEMA_VERSION
        val version = versionElement.jsonPrimitive.intOrNull
            ?: throw WaitUntilControlJournalDivergenceException(
                "schemaVersion malformed in $file",
            )
        if (version != WaitUntilControlJournal.SCHEMA_VERSION) {
            throw WaitUntilControlJournalDivergenceException(
                "unsupported schemaVersion $version in $file; " +
                    "supported is ${WaitUntilControlJournal.SCHEMA_VERSION}",
            )
        }
        return version
    }

    private fun requireFingerprintHex(value: String, file: Path) {
        val valid = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
        if (!valid) {
            throw WaitUntilControlJournalDivergenceException(
                "fingerprint malformed in $file: $value",
            )
        }
    }

    private fun requireCoherentHistory(header: String, attempts: List<PersistedWaitUntilAttempt>, file: Path) {
        if (attempts.map { it.attempt }.distinct().size != attempts.size) {
            throw WaitUntilControlJournalDivergenceException(
                "duplicate attempt rows in $file",
            )
        }
        if (attempts.any { it.fingerprint.isEmpty() }) {
            throw WaitUntilControlJournalDivergenceException(
                "attempt without fingerprint in $file",
            )
        }
        val distinct = attempts.map { it.fingerprint }.distinct()
        if (header.isNotEmpty()) {
            if (distinct.any { it != header }) {
                throw WaitUntilControlJournalDivergenceException(
                    "inconsistent attempt fingerprints in $file: header=$header rows=$distinct",
                )
            }
        } else if (distinct.size > 1) {
            throw WaitUntilControlJournalDivergenceException(
                "inconsistent attempt fingerprints in $file: rows=$distinct",
            )
        }
    }

    private fun agreedFingerprint(file: WaitUntilControlFile): String =
        file.fingerprint.ifEmpty { file.attempts.firstOrNull()?.fingerprint.orEmpty() }

    private fun writeFile(controlOpId: String, contents: WaitUntilControlFile) {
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
                        put("currentBackoffMs", a.currentBackoffMs)
                        put("fingerprint", a.fingerprint)
                    })
                }
            })
        }
        val tmp = Files.createTempFile(file.parent, "waituntil-ctrl-", ".tmp")
        try {
            Files.writeString(tmp, JSON.encodeToString(payload), Charsets.UTF_8)
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun List<PersistedWaitUntilAttempt>.plusOne(new: PersistedWaitUntilAttempt): List<PersistedWaitUntilAttempt> =
        filter { it.attempt != new.attempt } + new

    private companion object {
        private val JSON = Json {
            prettyPrint = false
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    }
}

@Serializable
internal data class WaitUntilControlFile(
    val schemaVersion: Int,
    val controlOpId: String,
    val fingerprint: String,
    val attempts: List<PersistedWaitUntilAttempt>,
)

/**
 * One persisted poll attempt. Each attempt carries the fingerprint it ran
 * under; the file header repeats the single fingerprint every row must
 * agree with, and rows written before per-row fingerprints existed
 * resolve to the header on read.
 */
@Serializable
internal data class PersistedWaitUntilAttempt(
    val attempt: Int,
    val status: OperationStatus,
    val currentBackoffMs: Long,
    val fingerprint: String,
)
