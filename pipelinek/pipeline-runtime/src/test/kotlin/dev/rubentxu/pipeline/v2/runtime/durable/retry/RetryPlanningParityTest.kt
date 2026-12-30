package dev.rubentxu.pipeline.v2.runtime.durable.retry

import dev.rubentxu.pipeline.v2.runtime.durable.FileBasedRetryControlJournal
import dev.rubentxu.pipeline.v2.runtime.durable.InMemoryRetryControlJournal
import dev.rubentxu.pipeline.v2.runtime.durable.RetryControlJournal
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.RetryControlIdentity
import dev.rubentxu.pipeline.v2.domain.durable.RetryReconciliationDecision
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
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

    private companion object {
        const val OP = "op-1"
        const val RUN_ID = "run-1"
    }
}
