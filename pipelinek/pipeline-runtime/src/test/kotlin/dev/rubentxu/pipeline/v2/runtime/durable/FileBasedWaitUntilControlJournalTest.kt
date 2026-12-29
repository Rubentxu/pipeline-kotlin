package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilControlIdentity
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilReconciliationDecision
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilReconciliationInput
import dev.rubentxu.pipeline.v2.domain.durable.WaitUntilReconciler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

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


    private companion object {
        const val OP = "op-1"
    }
}
