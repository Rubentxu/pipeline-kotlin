package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilControlIdentity
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilReconciliationDecision
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilReconciliationInput
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilReconciler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.StandardCopyOption

/**
 * The per-attempt fingerprint is the contract a poll attempt ran under.
 * The header of the control file repeats the one fingerprint every row
 * must agree with; a history that mixes fingerprints is incoherent and
 * must be refused before any new poll is dispatched and before any
 * incompatible row is written over it.
 */
class FileBasedWaitUntilControlJournalTest {

    @TempDir
    lateinit var dir: Path

    private val fpA = Fingerprint("a".repeat(64))
    private val fpB = Fingerprint("b".repeat(64))

    private fun journal() = FileBasedWaitUntilControlJournal(dir)

    private fun controlFile(): Path =
        dir.resolve("wait-until-control/${Sha256.ofText(OP)}.attempts.json")

    private fun rows(journal: FileBasedWaitUntilControlJournal, current: Fingerprint = fpA) =
        journal.readState(OP, 10, 100, current).controlRows

    private fun reconcile(rows: List<dev.rubentxu.pipeline.v2.domain.durable.WaitUntilControlRowSnapshot>, current: Fingerprint) =
        WaitUntilReconciler.reconcile(
            WaitUntilReconciliationInput(
                controlIdentity = WaitUntilControlIdentity(OP),
                initialRecurrencePeriodMs = 10,
                maxBackoffMs = 100,
                currentFingerprint = current,
                controlRows = rows,
            ),
        )

    private fun writeRaw(text: String) {
        Files.createDirectories(controlFile().parent)
        Files.writeString(controlFile(), text)
    }

    private fun assertRejectedWithoutEcho(raw: String, reason: String, sentinel: String) {
        writeRaw(raw)
        val before = Files.readString(controlFile())
        val error = assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            rows(journal())
        }
        assertEquals(before, Files.readString(controlFile()))
        val message = error.message ?: ""
        assertTrue(message.contains(reason), "expected '$reason' in: $message")
        assertFalse(message.contains(sentinel), "message echoes file content: $message")
    }

    private fun attemptJson(attempt: Int, status: String, fingerprint: String?) =
        buildString {
            append("{\"attempt\":$attempt,\"status\":\"$status\",\"currentBackoffMs\":10")
            if (fingerprint != null) append(",\"fingerprint\":\"$fingerprint\"")
            append("}")
        }

    private fun fileJson(schemaVersion: Int, header: String, attempts: List<String>) =
        "{\"schemaVersion\":$schemaVersion,\"controlOpId\":\"$OP\",\"fingerprint\":\"$header\"," +
            "\"attempts\":[${attempts.joinToString(",")}]}"

    @Test
    fun mixedFingerprintAttemptIsRejectedBeforeWritingAndFileStaysIntact() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.FAILED)
        val before = Files.readString(controlFile())

        assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            journal.beginAttempt(OP, 2, 20, fpB, OperationStatus.RUNNING)
        }

        assertEquals(before, Files.readString(controlFile()))
        assertEquals(listOf(fpA), rows(journal).map { it.fingerprint })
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

        assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            rows(journal(), fpB)
        }
    }

    @Test
    fun coherentHistoryKeepsPerAttemptFingerprint() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.FAILED)
        journal.beginAttempt(OP, 2, 20, fpA, OperationStatus.RUNNING)

        val read = rows(journal)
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

        assertEquals(listOf(fpA, fpA), rows(journal()).map { it.fingerprint })
    }

    @Test
    fun headerlessRowsKeepTheirOwnFingerprint() {
        writeRaw(fileJson(1, "", listOf(attemptJson(1, "RUNNING", fpA.hex))))

        assertEquals(listOf(fpA), rows(journal()).map { it.fingerprint })
    }

    @Test
    fun futureSchemaVersionIsRejectedOnRead() {
        writeRaw(fileJson(99, fpA.hex, listOf(attemptJson(1, "RUNNING", fpA.hex))))

        assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            rows(journal())
        }
    }

    @Test
    fun nonObjectRootIsRejectedAsDivergence() {
        writeRaw("[]")

        assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            rows(journal())
        }
    }

    @Test
    fun absentSchemaVersionIsInheritedAsCurrentAndUpgradedOnWrite() {
        writeRaw(
            "{\"controlOpId\":\"$OP\",\"fingerprint\":\"${fpA.hex}\"," +
                "\"attempts\":[${attemptJson(1, "RUNNING", fpA.hex)}]}",
        )
        assertEquals(1, rows(journal()).size)

        journal().beginAttempt(OP, 2, 10, fpA, OperationStatus.RUNNING)

        assertTrue(Files.readString(controlFile()).contains("\"schemaVersion\":1"))
    }

    @Test
    fun futureSchemaVersionIsRejectedWithoutRewritingTheFile() {
        writeRaw(fileJson(99, fpA.hex, listOf(attemptJson(1, "RUNNING", fpA.hex))))
        val before = Files.readString(controlFile())

        val error = assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            rows(journal())
        }
        assertTrue(error.message!!.contains("unsupported schemaVersion"))
        assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            journal().beginAttempt(OP, 2, 10, fpA, OperationStatus.RUNNING)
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
                "\"currentBackoffMs\":10,\"fingerprint\":\"${fpA.hex}\"}".plus(tail),
            "attempt malformed",
            "SENTINEL-ORDINAL",
        )
        assertRejectedWithoutEcho(
            head + "{\"attempt\":\"1\",\"status\":\"RUNNING\"," +
                "\"currentBackoffMs\":10,\"fingerprint\":\"${fpA.hex}\"}".plus(tail),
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
    fun invalidBackoffIsRejectedSpecificallyWithoutEchoingTheValue() {
        val head = "{\"schemaVersion\":1,\"controlOpId\":\"$OP\",\"fingerprint\":\"${fpA.hex}\",\"attempts\":[{"
        val tail = "\"status\":\"RUNNING\",\"fingerprint\":\"${fpA.hex}\"}]}"
        assertRejectedWithoutEcho(
            head + "\"attempt\":1,\"currentBackoffMs\":-5," + tail,
            "currentBackoffMs must be >= 0",
            "SENTINEL-BACKOFF",
        )
        assertRejectedWithoutEcho(
            head + "\"attempt\":1,\"currentBackoffMs\":\"SENTINEL-BACKOFF\"," + tail,
            "currentBackoffMs malformed",
            "SENTINEL-BACKOFF",
        )
        assertRejectedWithoutEcho(
            head + "\"attempt\":1," + tail,
            "currentBackoffMs missing",
            "SENTINEL-BACKOFF",
        )
    }

    @Test
    fun nonAtomicMoveFallbackReplacesTheFileWhenAtomicMoveIsUnsupported() {
        val tmp = dir.resolve("move-source.tmp")
        val target = dir.resolve("move-target.json")
        Files.writeString(tmp, "new")
        Files.writeString(target, "old")
        val seen = mutableListOf<String>()

        replaceControlFile(tmp, target) { source, dest, options ->
            seen += if (options.contains(StandardCopyOption.ATOMIC_MOVE)) "atomic" else "plain"
            if (options.contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw AtomicMoveNotSupportedException(source.toString(), dest.toString(), "unsupported in test")
            }
            Files.move(source, dest, *options)
        }

        assertEquals(listOf("atomic", "plain"), seen)
        assertEquals("new", Files.readString(target))
        assertFalse(Files.exists(tmp))
    }

    @Test
    fun updateStatusWithForeignFingerprintIsRejectedWithoutWriting() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)
        val before = Files.readString(controlFile())

        assertThrows(WaitUntilControlJournalDivergenceException::class.java) {
            journal.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpB)
        }

        assertEquals(before, Files.readString(controlFile()))
    }

    @Test
    fun resumeSuccessDoesNotScheduleAnotherPoll() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)
        journal.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpA)

        val read = rows(journal)
        val decision = reconcile(read, fpA)

        assertEquals(WaitUntilReconciliationDecision.AdvanceAfterPredicateSatisfied(1), decision)
        assertEquals(1, rows(journal).size)
    }

    @Test
    fun resumeFailureAdvancesByDecisionNotByRead() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)
        journal.updateStatus(OP, 1, OperationStatus.FAILED, fpA)

        val read = rows(journal)
        val decision = reconcile(read, fpA)

        val advance = decision as WaitUntilReconciliationDecision.AdvanceAfterPredicateUnsatisfied
        assertEquals(2, advance.attempt)
        assertEquals(1, rows(journal).size)
    }

    @Test
    fun resumeAbortedReportsThePersistedAttempt() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)
        journal.updateStatus(OP, 1, OperationStatus.ABORTED, fpA)

        val read = rows(journal)
        val decision = reconcile(read, fpA)

        val aborted = decision as WaitUntilReconciliationDecision.Aborted
        assertEquals(1, aborted.attempt)
        assertEquals(1, rows(journal).size)
    }

    @Test
    fun divergentCurrentFingerprintIsRejectedBeforeDispatch() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)

        val decision = reconcile(rows(journal, fpA), fpB)

        assertEquals(true, decision is WaitUntilReconciliationDecision.RejectDivergence)
        assertEquals(OperationStatus.RUNNING, rows(journal).single().status)
    }


    @Test
    fun repeatedBeginWithSameStatusDoesNotRewriteTheFile() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)
        journal.beginAttempt(OP, 2, 20, fpA, OperationStatus.RUNNING)
        val file = controlFile()
        val sentinel = FileTime.fromMillis(1_000_000L)
        Files.setLastModifiedTime(file, sentinel)
        val before = Files.readString(file)

        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)

        assertEquals(sentinel, Files.getLastModifiedTime(file))
        assertEquals(before, Files.readString(file))
        assertEquals(listOf(1, 2), rows(journal).map { it.attempt })
    }

    @Test
    fun reBeginWithNewStatusAppendsTheRowAtTheEnd() {
        val journal = journal()
        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.RUNNING)
        journal.beginAttempt(OP, 2, 20, fpA, OperationStatus.RUNNING)
        journal.beginAttempt(OP, 3, 30, fpA, OperationStatus.RUNNING)

        journal.beginAttempt(OP, 1, 10, fpA, OperationStatus.FAILED)

        val text = Files.readString(controlFile())
        val failedAt = text.indexOf("\"attempt\":1")
        val secondAt = text.indexOf("\"attempt\":2")
        val thirdAt = text.indexOf("\"attempt\":3")
        assertTrue(
            secondAt >= 0 && thirdAt > secondAt && failedAt > thirdAt,
            "replaced row must move to the end: $text",
        )
        val read = rows(journal)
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
