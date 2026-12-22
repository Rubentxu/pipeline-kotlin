package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.RunId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.UncheckedIOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The naming border of the last-run record.
 *
 * The guarantee: the durable name of a definition is the definition itself, and
 * an identity that cannot carry that name is refused at the border, with the
 * reason stated, leaving no durable location behind.
 *
 * The record of a definition is a file whose name IS the definition identity,
 * exactly as the lease of a run is a file whose name is the run identity. So the
 * same law applies: a name that depends on the filesystem's case distinction
 * would let two definitions share one record, and `--resume` would read the
 * record of the other one — the run of a different definition — without any sign
 * that they were not the definition it asked for. On a volume that folds case
 * (APFS by default, exFAT), `MyPipeline` and `mypipeline` are the same file.
 *
 * The identities the product mints are content digests, so they are already
 * lowercase; the rule is here so that the guarantee does not depend on that
 * coincidence.
 *
 * The third test is the other side of the same discrimination: a guard that
 * refused every identity would satisfy the refusal rows and break the product.
 */
class RunIdDirectoryTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a nameable definition names its own record`() {
        val root = tempDir.resolve("last-run")
        val definitionId = DefinitionId("9f1c2e5a0b3d4f6a8c1e2d4b6f8a0c12")

        RunIdDirectory(root).record(definitionId, RunId("run-1"), CorrelationId("corr-1"))

        val found = assertInstanceOf(
            StoredRunId.Found::class.java,
            RunIdDirectory(root).findLastRunId(definitionId),
        )
        assertEquals(RunId("run-1"), found.runId)
        assertTrue(
            Files.isRegularFile(root.resolve("9f1c2e5a0b3d4f6a8c1e2d4b6f8a0c12")),
            "the record must be named after the definition, verbatim",
        )

        // A registry directory occupied by a file refuses with the exception the
        // KDoc documents, the refusal of the filesystem kept as its cause.
        val thrown = assertThrows(UncheckedIOException::class.java) {
            RunIdDirectory(Files.createFile(tempDir.resolve("occupied"))).record(DefinitionId("sample"), RunId("run-01"))
        }
        assertTrue(thrown.cause is FileAlreadyExistsException, "the filesystem refusal is kept as the cause: <${thrown.cause}>")
    }

    @Test
    fun `an identity that only differs in case cannot name the record`() {
        val root = tempDir.resolve("last-run")

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            RunIdDirectory(root).record(DefinitionId("MyPipeline"), RunId("run-1"))
        }
        assertTrue(
            thrown.message?.contains("MyPipeline") == true,
            "the refusal must name the identity it refused: <${thrown.message}>",
        )
        assertTrue(
            thrown.message?.contains("lowercase") == true,
            "the refusal must name the reason it refuses: <${thrown.message}>",
        )
    }

    @Test
    fun `a refused identity leaves no durable location behind`() {
        val root = tempDir.resolve("last-run")

        assertThrows(IllegalArgumentException::class.java) {
            RunIdDirectory(root).record(DefinitionId("MyPipeline"), RunId("run-1"))
        }
        assertFalse(
            Files.exists(root),
            "a refused identity must not leave a durable location behind, not even an empty one",
        )
    }

    /**
     * A one-line record is legacy; a two-line record is not.
     *
     * The line count is the era signal the run-inputs carrier decides absence with: a
     * one-line record (run id only) provably predates the correlation and the carrier, so
     * its run may legitimately carry no recorded parameters, while a two-line record's run
     * was recorded by a build that writes the carrier file and must be refused without it.
     */
    @Test
    fun `a one-line record is legacy and a two-line record is not`() {
        val root = tempDir.resolve("last-run")
        val directory = RunIdDirectory(root)
        val definitionId = DefinitionId("9f1c2e5a0b3d4f6a8c1e2d4b6f8a0c12")
        directory.record(definitionId, RunId("run-modern"), CorrelationId("corr-1"))

        val modern = assertInstanceOf(
            StoredRunId.Found::class.java,
            directory.findLastRunId(definitionId),
        )
        assertFalse(modern.legacyFormat, "a two-line record is not a legacy record")

        Files.createDirectories(root)
        Files.writeString(root.resolve(definitionId.value), "run-old\n")
        val legacy = assertInstanceOf(
            StoredRunId.Found::class.java,
            directory.findLastRunId(definitionId),
        )
        assertEquals(RunId("run-old"), legacy.runId)
        assertTrue(legacy.legacyFormat, "a one-line record is a legacy record")
    }

    @Test
    fun `a refused identity is refused on the way back too`() {
        val root = tempDir.resolve("last-run")
        RunIdDirectory(root).record(DefinitionId("pipeline"), RunId("run-1"))

        // The way back is the way `--resume` reads: an identity that cannot
        // name the record cannot read one either, and it says so instead of
        // answering with the record of a neighbour.
        assertThrows(IllegalArgumentException::class.java) {
            RunIdDirectory(root).findLastRunId(DefinitionId("Pipeline"))
        }
    }

    /**
     * A two-line record carries the correlation it was recorded with.
     *
     * The stored correlation is the identity a resume answers to: reading the
     * record must hand it back, not a fresh token minted by the reader.
     */
    @Test
    fun `a two-line record carries its stored correlation`() {
        val root = tempDir.resolve("last-run")
        val definitionId = DefinitionId("sample")
        RunIdDirectory(root).record(definitionId, RunId("run-01"), CorrelationId("stored"))

        val found = assertInstanceOf(
            StoredRunId.Found::class.java,
            RunIdDirectory(root).findLastRunId(definitionId),
        )
        assertEquals(RunId("run-01"), found.runId)
        assertEquals(CorrelationId("stored"), found.correlationId, "the stored correlation is read back")
        assertFalse(found.legacyFormat, "a two-line record is not a legacy record")
    }

    /**
     * A three-line record is refused instead of read as a legacy identity.
     *
     * No writer of this product writes a third line, so the extra line cannot be
     * told from corruption: the record has neither the legacy shape (one line)
     * nor a valid modern one (a correlation line and nothing after it), and a
     * resume over it must refuse by name instead of admitting the run as
     * historical, with no recorded parameters.
     */
    @Test
    fun `a three-line record is refused instead of read as a legacy identity`() {
        val root = tempDir.resolve("last-run")
        Files.createDirectories(root)
        Files.writeString(root.resolve("sample"), "run-01\n\nunexpected\n")

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            RunIdDirectory(root).findLastRunId(DefinitionId("sample"))
        }
        assertTrue(
            thrown.message?.contains("neither a legacy identity nor a valid correlation line") == true,
            "the refusal must name the shape it refuses: <${thrown.message}>",
        )
        assertTrue(
            thrown.message?.contains("sample") == true,
            "the refusal must name the record it refuses: <${thrown.message}>",
        )
    }

    /**
     * A two-line record whose correlation line is blank is refused the same way.
     *
     * A blank second line is not a legacy record — those have one line — and not
     * a modern one either: it carries no correlation a resume could answer to,
     * so the ambiguity refuses instead of being read as history.
     */
    @Test
    fun `a two-line record with a blank correlation line is refused`() {
        val root = tempDir.resolve("last-run")
        Files.createDirectories(root)
        Files.writeString(root.resolve("sample"), "run-01\n\n")

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            RunIdDirectory(root).findLastRunId(DefinitionId("sample"))
        }
        assertTrue(
            thrown.message?.contains("neither a legacy identity nor a valid correlation line") == true,
            "the refusal must name the shape it refuses: <${thrown.message}>",
        )
    }
}
