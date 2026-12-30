package dev.rubentxu.pipeline.v2.runtime.durable.retry

import dev.rubentxu.pipeline.v2.runtime.durable.ChildRowReader
import dev.rubentxu.pipeline.v2.runtime.durable.FileBasedRetryControlJournal
import dev.rubentxu.pipeline.v2.runtime.durable.InMemoryRetryControlJournal
import dev.rubentxu.pipeline.v2.runtime.durable.RetryControlJournal
import dev.rubentxu.pipeline.v2.runtime.durable.RetryControlJournalDivergenceException
import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.RetryChildRowSnapshot
import dev.rubentxu.pipeline.v2.domain.durable.RetryControlIdentity
import dev.rubentxu.pipeline.v2.domain.durable.RetryReconciliationDecision
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Planning is one law over two storages: the same persisted history
 * resumes, exhausts or diverges identically over the in-memory journal
 * and over the file journal. Each row drives the same call sequence
 * through both adapters and compares the decisions. The engine rows add
 * the other half: planning writes nothing, and the body effect runs
 * only after begin-attempt persistence has returned.
 */
class RetryPlanningParityTest {

    @TempDir
    lateinit var dir: Path

    private val fpA = Fingerprint("a".repeat(64))
    private val fpB = Fingerprint("b".repeat(64))

    private fun journals(): List<RetryControlJournal> = listOf(
        InMemoryRetryControlJournal(),
        FileBasedRetryControlJournal(dir),
    )

    private fun driver(
        journal: RetryControlJournal,
        fingerprint: Fingerprint = fpA,
        maxAttempts: Int = 3,
    ) = RetryReconciliationDriver(
        journal = journal,
        identity = RetryControlIdentity(OP),
        controlOpId = OP,
        parentBodyPath = emptyList(),
        fingerprint = fingerprint,
        maxAttempts = maxAttempts,
        runId = RUN_ID,
        stageIndex = 0,
        stepIndex = 0,
    )

    private fun state(journal: RetryControlJournal) =
        journal.readState(OP, RUN_ID, 0, 0, emptyList(), 3, fpA)

    @Test
    fun resumedSuccessIsReusedIdenticallyByMemoryAndFile() {
        for (journal in journals()) {
            journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
            journal.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpA)

            assertEquals(
                RetryReconciliationDecision.ReuseSuccess(1),
                driver(journal).plan(),
            )
        }
    }

    @Test
    fun exhaustedFailureAdvancesOrExhaustsIdenticallyByMemoryAndFile() {
        for (journal in journals()) {
            journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
            journal.updateStatus(OP, 1, OperationStatus.FAILED, fpA)

            assertEquals(
                RetryReconciliationDecision.AdvanceAfterFailure(1, 2),
                driver(journal).plan(),
            )
            assertEquals(
                RetryReconciliationDecision.ReuseFailure(1),
                driver(journal, maxAttempts = 1).plan(),
            )
        }
    }

    @Test
    fun childProvenSuccessResumesIdenticallyByMemoryAndFile() {
        val child = RetryChildRowSnapshot(
            attempt = 1,
            childIndex = 0,
            status = OperationStatus.SUCCEEDED,
            fingerprint = fpA,
        )
        val reader = object : ChildRowReader {
            override fun childrenForControlOpId(
                controlOpId: String,
                runId: String,
                stageIndex: Int,
                stepIndex: Int,
                parentBodyPath: List<BlockSegment>,
                maxAttempts: Int,
            ): List<RetryChildRowSnapshot> = listOf(child)
        }
        val withChildren = listOf(
            InMemoryRetryControlJournal(reader),
            FileBasedRetryControlJournal(dir, reader),
        )
        for (journal in withChildren) {
            journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)

            assertEquals(
                RetryReconciliationDecision.CloseSuccessFromChild(1),
                driver(journal).plan(),
            )
        }
    }

    @Test
    fun divergentFingerprintIsRejectedIdenticallyByMemoryAndFile() {
        val decisions = mutableListOf<RetryReconciliationDecision>()
        for (journal in journals()) {
            journal.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)

            decisions += driver(journal, fingerprint = fpB).plan()
            assertThrows(RetryControlJournalDivergenceException::class.java) {
                journal.beginAttempt(OP, 2, fpB, OperationStatus.RUNNING)
            }
            assertThrows(RetryControlJournalDivergenceException::class.java) {
                journal.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpB)
            }
            val rows = state(journal).controlRows
            assertEquals(listOf(OperationStatus.RUNNING), rows.map { it.status })
            assertEquals(listOf(fpA), rows.map { it.fingerprint })
        }
        assertEquals(decisions[0], decisions[1])
        assertTrue(decisions[0] is RetryReconciliationDecision.RejectDivergence)
    }

    @Test
    fun planningWritesNothingOnEitherJournal() {
        for (journal in journals()) {
            assertEquals(
                RetryReconciliationDecision.ScheduleAttempt(1),
                driver(journal).plan(),
            )
            assertTrue(state(journal).controlRows.isEmpty())
        }
        val controlFile = dir.resolve("retry-control/${Sha256.ofText(OP)}.attempts.json")
        assertFalse(Files.exists(controlFile), "planning must not create the control file")

        val seeded = FileBasedRetryControlJournal(dir)
        seeded.beginAttempt(OP, 1, fpA, OperationStatus.RUNNING)
        seeded.updateStatus(OP, 1, OperationStatus.SUCCEEDED, fpA)
        val before = Files.readString(controlFile)
        driver(seeded).plan()
        assertEquals(before, Files.readString(controlFile))
    }

    private companion object {
        const val OP = "op-1"
        const val RUN_ID = "run-1"
    }
}
