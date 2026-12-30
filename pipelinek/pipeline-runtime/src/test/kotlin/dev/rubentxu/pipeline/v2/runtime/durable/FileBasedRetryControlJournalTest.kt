package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.RetryControlIdentity
import dev.rubentxu.pipeline.v2.domain.durable.RetryReconciliationDecision
import dev.rubentxu.pipeline.v2.domain.durable.RetryReconciliationInput
import dev.rubentxu.pipeline.v2.domain.durable.RetryReconciler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * The per-attempt fingerprint is the contract an attempt ran under.
 * The header of the control file repeats the one fingerprint every row
 * must agree with; a history that mixes fingerprints is incoherent and
 * must be refused before any new attempt is dispatched and before any
 * incompatible row is written over it.
 */
class FileBasedRetryControlJournalTest {

    @TempDir
    lateinit var dir: Path

    private val fpA = Fingerprint("a".repeat(64))
    private val fpB = Fingerprint("b".repeat(64))

    private fun journal() = FileBasedRetryControlJournal(dir)

    private fun controlFile(): Path =
        dir.resolve("retry-control/${Sha256.ofText(OP)}.attempts.json")

    private fun state(journal: FileBasedRetryControlJournal, maxAttempts: Int = 3) =
        journal.readState(OP, "run-1", 0, 0, emptyList(), maxAttempts, fpA)

    private fun reconcile(journal: FileBasedRetryControlJournal, maxAttempts: Int, current: Fingerprint) =
        RetryReconciler.reconcile(
            RetryReconciliationInput(
                controlIdentity = RetryControlIdentity(OP),
                maxAttempts = maxAttempts,
                currentFingerprint = current,
                controlRows = state(journal, maxAttempts).controlRows,
                childrenByAttempt = state(journal, maxAttempts).childrenByAttempt,
                preControlChildren = state(journal, maxAttempts).preControlChildren,
            ),
        )

    private fun writeRaw(text: String) {
        Files.createDirectories(controlFile().parent)
        Files.writeString(controlFile(), text)
    }

    private fun assertRejectedWithoutEcho(raw: String, reason: String, sentinel: String) {
        writeRaw(raw)
        val before = Files.readString(controlFile())
        val error = assertThrows(RetryControlJournalDivergenceException::class.java) {
            state(journal())
        }
        assertEquals(before, Files.readString(controlFile()))
        val message = error.message ?: ""
        assertTrue(message.contains(reason), "expected '$reason' in: $message")
        assertFalse(message.contains(sentinel), "message echoes file content: $message")
    }

    private fun attemptJson(attempt: Int, status: String, fingerprint: String?) =
        buildString {
            append("{\"attempt\":$attempt,\"status\":\"$status\"")
            if (fingerprint != null) append(",\"fingerprint\":\"$fingerprint\"")
            append("}")
        }

    private fun fileJson(schemaVersion: Int, header: String, attempts: List<String>) =
        "{\"schemaVersion\":$schemaVersion,\"controlOpId\":\"$OP\",\"fingerprint\":\"$header\"," +
            "\"attempts\":[${attempts.joinToString(",")}]}"

    @Test
    fun mixedFingerprintAttemptIsRejectedBeforeWritingAndFileStaysIntact() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.FAILED)
        val before = Files.readString(controlFile())

        assertThrows(RetryControlJournalDivergenceException::class.java) {
            journal.beginAttempt(OP, 2, fpB, OperationStatus.RUNNING)
        }

        assertEquals(before, Files.readString(controlFile()))
        assertEquals(listOf(fpA), state(journal).controlRows.map { it.fingerprint })
    }

    @Test
    fun mixedFingerprintHistoryIsRejectedOnRead() {
        writeRaw(
            fileJson(
                1, fpB.hex,
                listOf(
                    attemptJson(1, "FAILED", fpA.hex),
                    attemptJson(2, "RUNNING", fpB.hex),
                ),
            ),
        )

        assertThrows(RetryControlJournalDivergenceException::class.java) {
            state(journal())
        }
    }

    @Test
    fun coherentHistoryKeepsPerAttemptFingerprint() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.FAILED)
        journal.beginAttempt(OP, 2, fpA, OperationStatus.RUNNING)

        val read = state(journal).controlRows
        assertEquals(listOf(1, 2), read.map { it.attempt })
        assertEquals(listOf(fpA, fpA), read.map { it.fingerprint })
        assertEquals(
            listOf(OperationStatus.FAILED, OperationStatus.RUNNING),
            read.map { it.status },
        )
    }

    @Test
    fun legacyRowsWithoutRowFingerprintInheritHeaderFingerprint() {
        writeRaw(
            fileJson(
                1, fpA.hex,
                listOf(
                    attemptJson(1, "FAILED", null),
                    attemptJson(2, "RUNNING", null),
                ),
            ),
        )

        assertEquals(listOf(fpA, fpA), state(journal()).controlRows.map { it.fingerprint })
    }

    @Test
    fun headerlessRowsKeepTheirOwnFingerprint() {
        writeRaw(fileJson(1, "", listOf(attemptJson(1, "RUNNING", fpA.hex))))

        assertEquals(listOf(fpA), state(journal()).controlRows.map { it.fingerprint })
    }

    @Test
    fun futureSchemaVersionIsRejectedOnRead() {
        writeRaw(fileJson(99, fpA.hex, listOf(attemptJson(1, "RUNNING", fpA.hex))))

        assertThrows(RetryControlJournalDivergenceException::class.java) {
            state(journal())
        }
    }

    @Test
    fun nonObjectRootIsRejectedAsDivergence() {
        writeRaw("[]")

        assertThrows(RetryControlJournalDivergenceException::class.java) {
            state(journal())
        }
    }

    @Test
    fun absentSchemaVersionIsInheritedAsCurrentAndUpgradedOnWrite() {
        writeRaw(
            "{\"controlOpId\":\"$OP\",\"fingerprint\":\"${fpA.hex}\"," +
                "\"attempts\":[${attemptJson(1, "RUNNING", fpA.hex)}]}",
        )
        assertEquals(1, state(journal()).controlRows.size)

        journal().beginAttempt(OP, 2, fpA, OperationStatus.RUNNING)

        assertTrue(Files.readString(controlFile()).contains("\"schemaVersion\":1"))
    }

    @Test
    fun futureSchemaVersionIsRejectedWithoutRewritingTheFile() {
        writeRaw(fileJson(99, fpA.hex, listOf(attemptJson(1, "RUNNING", fpA.hex))))
        val before = Files.readString(controlFile())

        val error = assertThrows(RetryControlJournalDivergenceException::class.java) {
            state(journal())
        }
        assertTrue(error.message!!.contains("unsupported schemaVersion"))
        assertThrows(RetryControlJournalDivergenceException::class.java) {
            journal().beginAttempt(OP, 2, fpA, OperationStatus.RUNNING)
        }
        assertEquals(before, Files.readString(controlFile()))
    }

    @Test
    fun schemaVersionWithWrongTypeIsRejectedWithoutEchoingTheValue() {
        val attempts = "\"attempts\":[${attemptJson(1, "RUNNING", fpA.hex)}]"
        assertRejectedWithoutEcho(
            "{\"schemaVersion\":\"SENTINEL-VERSION\",\"controlOpId\":\"$OP\"," +
                "\"fingerprint\":\"${fpA.hex}\",$attempts}",
            "schemaVersion malformed",
            "SENTINEL-VERSION",
        )
        assertRejectedWithoutEcho(
            "{\"schemaVersion\":null,\"controlOpId\":\"$OP\"," +
                "\"fingerprint\":\"${fpA.hex}\",$attempts}",
            "schemaVersion malformed",
            "SENTINEL-VERSION",
        )
    }

    @Test
    fun nonObjectRootIsRejectedSpecificallyWithoutEchoingContent() {
        assertRejectedWithoutEcho("[\"SENTINEL-ROOT\"]", "not a JSON object", "SENTINEL-ROOT")
        assertRejectedWithoutEcho("\"SENTINEL-ROOT\"", "not a JSON object", "SENTINEL-ROOT")
    }

    @Test
    fun malformedJsonIsRejectedWithoutEchoingContent() {
        assertRejectedWithoutEcho("{SENTINEL-JSON", "not valid JSON", "SENTINEL-JSON")
    }

    @Test
    fun mismatchedControlIdentityIsRejectedWithoutEchoingTheStoredValue() {
        assertRejectedWithoutEcho(
            "{\"schemaVersion\":1,\"controlOpId\":\"SENTINEL-OP\"," +
                "\"fingerprint\":\"${fpA.hex}\",\"attempts\":[${attemptJson(1, "RUNNING", fpA.hex)}]}",
            "controlOpId mismatch",
            "SENTINEL-OP",
        )
    }

    @Test
    fun missingOrMalformedControlIdentityIsRejectedSpecifically() {
        val tail = "\"fingerprint\":\"${fpA.hex}\",\"attempts\":[${attemptJson(1, "RUNNING", fpA.hex)}]"
        assertRejectedWithoutEcho(
            "{\"schemaVersion\":1,$tail}",
            "controlOpId missing",
            "SENTINEL-OP",
        )
        assertRejectedWithoutEcho(
            "{\"schemaVersion\":1,\"controlOpId\":{\"v\":\"SENTINEL-OP\"},$tail}",
            "controlOpId malformed",
            "SENTINEL-OP",
        )
    }

    @Test
    fun duplicateAttemptOrdinalIsRejectedSpecifically() {
        val row = attemptJson(1, "RUNNING", fpA.hex)
        assertRejectedWithoutEcho(fileJson(1, fpA.hex, listOf(row, row)), "duplicate attempt", fpA.hex)
    }

    @Test
    fun unknownStatusIsRejectedWithoutEchoingTheToken() {
        assertRejectedWithoutEcho(
            fileJson(1, fpA.hex, listOf(attemptJson(1, "SENTINELSTATUS", fpA.hex))),
            "not a known OperationStatus",
            "SENTINELSTATUS",
        )
    }

    @Test
    fun malformedFingerprintIsRejectedWithoutEchoingTheValue() {
        assertRejectedWithoutEcho(
            fileJson(1, "SENTINEL-FP", listOf(attemptJson(1, "RUNNING", fpA.hex))),
            "fingerprint malformed",
            "SENTINEL-FP",
        )
    }

    @Test
    fun malformedAttemptOrdinalIsRejectedWithoutEchoingTheValue() {
        val head = "{\"schemaVersion\":1,\"controlOpId\":\"$OP\",\"fingerprint\":\"${fpA.hex}\",\"attempts\":["
        val tail = "]}"
        assertRejectedWithoutEcho(
            head + "{\"attempt\":\"SENTINEL-ORDINAL\",\"status\":\"RUNNING\"," +
                "\"fingerprint\":\"${fpA.hex}\"}".plus(tail),
            "attempt malformed",
            "SENTINEL-ORDINAL",
        )
        assertRejectedWithoutEcho(
            head + "{\"attempt\":\"1\",\"status\":\"RUNNING\"," +
                "\"fingerprint\":\"${fpA.hex}\"}".plus(tail),
            "attempt malformed",
            "SENTINEL-ORDINAL",
        )
    }

    @Test
    fun attemptsWithWrongTypeIsRejectedSpecificallyWithoutEchoingContent() {
        assertRejectedWithoutEcho(
            "{\"schemaVersion\":1,\"controlOpId\":\"$OP\",\"fingerprint\":\"${fpA.hex}\"," +
                "\"attempts\":{\"v\":\"SENTINEL-ATTEMPTS\"}}",
            "not a JSON array",
            "SENTINEL-ATTEMPTS",
        )
    }

    @Test
    fun updateStatusWithForeignFingerprintIsRejectedWithoutWriting() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        val before = Files.readString(controlFile())

        assertThrows(RetryControlJournalDivergenceException::class.java) {
            journal.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpB)
        }

        assertEquals(before, Files.readString(controlFile()))
    }

    @Test
    fun resumeSuccessReusesThePersistedOutcomeWithoutNewAttempt() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        journal.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpA)

        val decision = reconcile(journal, 3, fpA)

        assertEquals(RetryReconciliationDecision.ReuseSuccess(1), decision)
        assertEquals(1, state(journal).controlRows.size)
    }

    @Test
    fun resumeFailureAtBudgetExhaustsWithoutNewAttempt() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        journal.updateStatus(OP, 1, OperationStatus.FAILED, fpA)

        val decision = reconcile(journal, 1, fpA)

        assertEquals(RetryReconciliationDecision.ReuseFailure(1), decision)
        assertEquals(1, state(journal).controlRows.size)
    }

    @Test
    fun resumeAbortedRowIsReadBackAsPersisted() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        journal.updateStatus(OP, 1, OperationStatus.ABORTED, fpA)

        val read = state(journal).controlRows.single()
        val decision = reconcile(journal, 3, fpA)

        assertEquals(OperationStatus.ABORTED, read.status)
        assertEquals(fpA, read.fingerprint)
        assertEquals(RetryReconciliationDecision.AdvanceAfterFailure(1, 2), decision)
        assertEquals(1, state(journal).controlRows.size)
    }

    @Test
    fun divergentCurrentFingerprintIsRejectedBeforeDispatch() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)

        val decision = reconcile(journal, 3, fpB)

        assertEquals(true, decision is RetryReconciliationDecision.RejectDivergence)
        assertEquals(OperationStatus.RUNNING, state(journal).controlRows.single().status)
    }


    @Test
    fun repeatedBeginWithSameStatusDoesNotRewriteTheFile() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        journal.beginAttempt(OP, 2, fpA, OperationStatus.RUNNING)
        val file = controlFile()
        val sentinel = FileTime.fromMillis(1_000_000L)
        Files.setLastModifiedTime(file, sentinel)
        val before = Files.readString(file)

        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)

        assertEquals(sentinel, Files.getLastModifiedTime(file))
        assertEquals(before, Files.readString(file))
        assertEquals(listOf(1, 2), state(journal).controlRows.map { it.attempt })
    }

    @Test
    fun reBeginWithNewStatusAppendsTheRowAtTheEnd() {
        val journal = journal()
        journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        journal.beginAttempt(OP, 2, fpA, OperationStatus.RUNNING)
        journal.beginAttempt(OP, 3, fpA, OperationStatus.RUNNING)

        journal.beginAttempt(OP, 1, fpA, OperationStatus.FAILED)

        val text = Files.readString(controlFile())
        val failedAt = text.indexOf("\"attempt\":1")
        val secondAt = text.indexOf("\"attempt\":2")
        val thirdAt = text.indexOf("\"attempt\":3")
        assertTrue(
            secondAt >= 0 && thirdAt > secondAt && failedAt > thirdAt,
            "replaced row must move to the end: $text",
        )
        val read = state(journal).controlRows
        assertEquals(listOf(1, 2, 3), read.map { it.attempt })
        assertEquals(
            listOf(OperationStatus.FAILED, OperationStatus.RUNNING, OperationStatus.RUNNING),
            read.map { it.status },
        )
    }

    private companion object {
        const val OP = "op-1"
    }
}
