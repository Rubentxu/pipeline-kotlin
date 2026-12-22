package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.RunIdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * A reused run keeps the identity it was recorded with.
 *
 * The guarantee under trial: resuming or reusing a prior run answers with the
 * SAME run id and the SAME stored correlation, even when the invocation that
 * reaches it carries a correlation of its own. A legacy one-line record, which
 * stored no correlation, falls back to the invocation's token.
 */
class DurableRunSelectionTest {

    private val definitionId = DefinitionId("sample")

    private val freshGenerator = RunIdGenerator { RunId("run-fresh") }

    @Test
    fun `resuming reuses the run id and the stored correlation`(@TempDir root: Path) {
        val directory = recorded(root)

        val selection = selectDurableRun(
            DurableRunPolicy.ResumePriorRun,
            directory,
            definitionId,
            freshGenerator,
            correlationId = CorrelationId("fresh"),
        )

        val reused = assertInstanceOf(DurableRunSelection.Reused::class.java, selection)
        assertEquals(RunId("run-01"), reused.runId, "the resume did not reuse the recorded run id")
        assertEquals(
            CorrelationId("stored"),
            reused.correlationId,
            "the resume did not keep the correlation the run was recorded with",
        )
        assertFalse(reused.legacyRecord, "a two-line record is not a legacy record")

        // A fresh candidate cut after writing its inputs, before its identity was
        // confirmed and published, leaves an orphan record nobody points at: the
        // selection still answers with this run and its stored correlation. (Cut
        // before the writing, nothing of the candidate exists at all, and the
        // selection above is already that state.)
        RunInputsCarrier.record(root, "run-fresh", mapOf("branch" to "twice"))
        val again = selectDurableRun(DurableRunPolicy.ResumePriorRun, directory, definitionId, freshGenerator, CorrelationId("fresh"))
        assertEquals(RunId("run-01"), again.runId, "an interrupted candidate displaced the resumable run")
        assertEquals(CorrelationId("stored"), (again as DurableRunSelection.Reused).correlationId, "the resumable run lost its correlation")
    }

    @Test
    fun `reusing reuses the run id and the stored correlation`(@TempDir root: Path) {
        val directory = recorded(root)

        val selection = selectDurableRun(
            DurableRunPolicy.ReusePriorRun,
            directory,
            definitionId,
            freshGenerator,
            correlationId = CorrelationId("fresh"),
        )

        val reused = assertInstanceOf(DurableRunSelection.Reused::class.java, selection)
        assertEquals(RunId("run-01"), reused.runId, "the reuse did not reuse the recorded run id")
        assertEquals(
            CorrelationId("stored"),
            reused.correlationId,
            "the reuse did not keep the correlation the run was recorded with",
        )
        assertFalse(reused.legacyRecord, "a two-line record is not a legacy record")
    }

    /**
     * A legacy record stored no correlation, so the invocation's token answers.
     *
     * The fallback is the stored correlation's absence doing its one legitimate
     * job: history gets the token the reaching invocation brought, and is still
     * marked legacy so its missing inputs record stays admissible.
     */
    @Test
    fun `a legacy record falls back to the correlation of the invocation`(@TempDir root: Path) {
        val directory = RunIdDirectory(root.resolve("last-run"))
        Files.createDirectories(root.resolve("last-run"))
        Files.writeString(root.resolve("last-run/sample"), "run-old\n")

        val selection = selectDurableRun(
            DurableRunPolicy.ResumePriorRun,
            directory,
            definitionId,
            freshGenerator,
            correlationId = CorrelationId("fresh"),
        )

        val reused = assertInstanceOf(DurableRunSelection.Reused::class.java, selection)
        assertEquals(RunId("run-old"), reused.runId, "the resume did not reuse the legacy run id")
        assertEquals(
            CorrelationId("fresh"),
            reused.correlationId,
            "a legacy record has no stored correlation to keep",
        )
        assertTrue(reused.legacyRecord, "a one-line record is a legacy record")
    }

    /** A directory holding the modern record of [definitionId]: run-01, correlation stored. */
    private fun recorded(root: Path): RunIdDirectory {
        val directory = RunIdDirectory(root.resolve("last-run"))
        directory.record(definitionId, RunId("run-01"), CorrelationId("stored"))
        return directory
    }
}
