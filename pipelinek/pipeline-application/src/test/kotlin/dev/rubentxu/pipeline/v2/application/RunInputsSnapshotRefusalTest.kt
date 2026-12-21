package dev.rubentxu.pipeline.v2.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * The refusal of the snapshot of the parameters of a run, in the words the operator reads.
 *
 * ## The guarantee under trial
 *
 * That a run whose snapshot is refused says WHY, on the stream the operator reads, and
 * answers with the exit the taxonomy declares for a request the product did not understand.
 *
 * ## What the sentence carries, and what it does not
 *
 * It carries the WORD of the rule that broke and the DETAIL that says which rule it was,
 * both read from the authority that decided the refusal. It does NOT carry the content of
 * the document: neither the values the snapshot delivers nor the schema it speaks.
 *
 * ## Why each row asks for the word the AUTHORITY declared
 *
 * Because a sentence that carried a memorised word would pass a row that asks for that
 * word. Every row therefore reads the word from the reader's own decision — the authority
 * that refused — and asks the sentence to carry it, and the rows cover more than one rule,
 * so a word memorised for one rule cannot answer for another.
 *
 * ## Why each row DECLARES the rule its document breaks
 *
 * Because the reader is at once the judge and the witness. A row that asked the reader
 * which rule it decided and compared the sentence with that answer would move both sides
 * together when the reader decides wrong, and a reader that answers the wrong rule for a
 * document would pass. Which rule a document breaks is a property of the DOCUMENT, and the
 * test is the one that builds it: each row declares the rule it expects and asks the
 * reader's own decision to BE that rule. The word and the detail keep coming from the
 * reader, because they are its prose; the TYPE of the rule is the test's.
 *
 * ## What this does not freeze
 *
 * The detail of a refusal: it is the prose of the authority, and it changes when the
 * authority changes its prose. The word of the rule is not frozen either: it is read from
 * the authority on every row, so a rule that is renamed is renamed in the guard on the same
 * day.
 */
class RunInputsSnapshotRefusalTest {

    @Test
    fun `the refusal of a snapshot that speaks another schema is printed with the rule the reader declared`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"$OTHER_SCHEMA","values":{"target":"$SECRET"}}""")

        val refusal = capture { RunInputsReader.read(snapshot.toString()) }

        assertRefusal(
            refusal,
            authority = authorityOf(snapshot),
            expected = RunInputsSnapshotRefusal.TheSnapshotSpeaksAnotherSchema::class.java,
            echo = listOf(SECRET, OTHER_SCHEMA),
        )
    }

    @Test
    fun `the refusal of a file that cannot be read is printed with the rule the reader declared`(
        @TempDir root: Path,
    ) {
        val absent = root.resolve("absent.json")

        val refusal = capture { RunInputsReader.read(absent.toString()) }

        assertRefusal(
            refusal,
            authority = authorityOf(absent),
            expected = RunInputsSnapshotRefusal.TheSnapshotCannotBeRead::class.java,
            echo = emptyList(),
        )
    }

    @Test
    fun `the refusal of a text that is not a document is printed with the rule the reader declared`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, MARKER)

        val refusal = capture { RunInputsReader.read(snapshot.toString()) }

        assertRefusal(
            refusal,
            authority = authorityOf(snapshot),
            expected = RunInputsSnapshotRefusal.TheSnapshotIsNotADocumentThisBuildReads::class.java,
            echo = listOf(MARKER),
        )
    }

    @Test
    fun `the refusal of a document that is not an object is printed with the rule the reader declared`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """["$MARKER"]""")

        val refusal = capture { RunInputsReader.read(snapshot.toString()) }

        assertRefusal(
            refusal,
            authority = authorityOf(snapshot),
            expected = RunInputsSnapshotRefusal.TheSnapshotIsNotADocumentThisBuildReads::class.java,
            echo = listOf(MARKER),
        )
    }

    @Test
    fun `the refusal of a snapshot that carries no set of values is printed with the rule the reader declared`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"${RunInputsReader.SCHEMA}","values":[1,2]}""")

        val refusal = capture { RunInputsReader.read(snapshot.toString()) }

        assertRefusal(
            refusal,
            authority = authorityOf(snapshot),
            expected = RunInputsSnapshotRefusal.TheSnapshotCarriesNoValues::class.java,
            echo = listOf("[1,2]"),
        )
    }

    @Test
    fun `the refusal of the snapshot is about the snapshot and names no parameter`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"$OTHER_SCHEMA","values":{}}""")

        val refusal = capture { RunInputsReader.read(snapshot.toString()) }

        assertEquals(
            "the snapshot of the parameters is refused: <rule> (<detail>)",
            shapeOf(refusal.exit.message),
            "the sentence does not talk about the snapshot: '" + refusal.exit.message + "'",
        )
    }

    /**
     * A RECORDED snapshot without a values field is refused, never read as empty.
     *
     * The durable writer always writes the field, even for an empty set, so a
     * modern recorded file that lacks it is an incomplete entry: unknown data
     * must not become a deliberately empty selection. The refusal names the
     * rule and the file, and not the rest of the document's content.
     */
    @Test
    fun `a recorded snapshot without values is refused with the rule the reader declared`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"${RunInputsReader.SCHEMA}","note":"$SECRET"}""")

        val refusal = capture { RunInputsReader.readRecorded(snapshot) }

        assertRefusal(
            refusal,
            authority = RunInputsSnapshotRefusal.TheSnapshotCarriesNoValues(snapshot.toString()),
            expected = RunInputsSnapshotRefusal.TheSnapshotCarriesNoValues::class.java,
            echo = listOf(SECRET),
        )
    }

    /**
     * A RECORDED snapshot with an explicitly empty set of values is accepted.
     *
     * The empty map the writer writes for a run that delivered nothing is a
     * fact, not an absence: it admits the resume the snapshot without the
     * field above refuses.
     */
    @Test
    fun `a recorded snapshot with an explicitly empty set of values is accepted`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"${RunInputsReader.SCHEMA}","values":{}}""")

        assertEquals(
            emptyMap<String, String>(),
            RunInputsReader.readRecorded(snapshot),
            "the explicitly empty recorded set is the run that delivered nothing",
        )
    }

    /**
     * The INVOCATION snapshot keeps its older reading: no values field, no values.
     *
     * [RunInputsReader.read] serves the snapshot a service wrote for the child
     * it launched, where an absent field has always read as no values delivered.
     * The strictness belongs to the recorded carrier, whose writer's shape is
     * known; pinning the difference keeps the two readings from drifting together.
     */
    @Test
    fun `an invocation snapshot without values still reads as no values`(
        @TempDir root: Path,
    ) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"${RunInputsReader.SCHEMA}"}""")

        assertEquals(
            emptyMap<String, String>(),
            RunInputsReader.read(snapshot.toString()),
            "the invocation snapshot without the field carries no delivered values",
        )
    }

    /**
     * The refusal the operator read, and the facts it has to carry.
     *
     * The facts are the ones the guarantee names: the operator READ the sentence, the
     * sentence is ABOUT the snapshot, and it carries the WORD and the DETAIL that the
     * authority that decided the refusal declared — and NOT the content of the document.
     */
    private fun assertRefusal(
        refusal: Refusal,
        authority: RunInputsSnapshotRefusal,
        expected: Class<out RunInputsSnapshotRefusal>,
        echo: List<String>,
    ) {
        assertInstanceOf(
            expected,
            authority,
            "the reader decided another rule than the one this document breaks",
        )
        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refusal.exit,
            "a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refusal.exit.code, "the case of the taxonomy carries the code")
        assertTrue(
            refusal.stderr.contains(refusal.exit.message),
            "the operator read no sentence: '" + refusal.stderr + "'",
        )
        val sentence = partsOf(refusal.exit.message)
        assertEquals(
            authority.reason,
            sentence.groupValues[1],
            "the sentence does not carry the word of the rule the authority declared",
        )
        assertEquals(
            authority.detail,
            sentence.groupValues[2],
            "the sentence does not carry the detail the authority declared",
        )
        for (content in echo) {
            assertFalse(
                refusal.stderr.contains(content),
                "the refusal echoed the content of the document: '" + refusal.stderr + "'",
            )
        }
    }

    /**
     * The refusal the reader's own decision declares.
     *
     * The reader decides once and answers twice: the sentence and the refusal come from the
     * same decision. The row asks the reader for that decision, so the word the sentence
     * carries is the word the authority declared.
     *
     * What the decision is NOT is the oracle: the rule the document breaks is declared by
     * the row, and this answer only says which rule the reader decided for that document.
     */
    private fun authorityOf(snapshot: Path): RunInputsSnapshotRefusal {
        val outcome = RunInputsReader.of(snapshot)
        return assertInstanceOf(RunInputsSnapshotOutcome.Refused::class.java, outcome).refusal
    }

    /**
     * The parts of the sentence of a refusal: the word of the rule and the detail.
     *
     * A sentence that is not of that form is not the sentence of a refusal, and the row
     * that asks for it says so instead of reading a part that does not exist.
     */
    private fun partsOf(message: String): MatchResult =
        requireNotNull(SENTENCE.matchEntire(message)) {
            "the sentence does not have the form of a refusal: '$message'"
        }

    /**
     * The sentence with the parts that differ from rule to rule replaced by their MARKERS.
     */
    private fun shapeOf(message: String): String {
        val sentence = partsOf(message)
        return message
            .replace(sentence.groupValues[2], "<detail>")
            .replace(sentence.groupValues[1], "<rule>")
    }

    /**
     * The refusal the call raised, and what the operator read while it was raised.
     *
     * The stream is the one the CLI writes to, and it is restored before the row ends.
     */
    private fun capture(block: () -> Unit): Refusal {
        val bytes = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(bytes, true, Charsets.UTF_8.name()))
        try {
            block()
        } catch (refused: CommandRefused) {
            System.err.flush()
            return Refusal(refused.exit, bytes.toString(Charsets.UTF_8))
        } finally {
            System.setErr(original)
        }
        throw AssertionError("the call did not refuse the run")
    }

    /** The refusal a route gave, and what the operator read while it was raised. */
    private data class Refusal(val exit: CliExit, val stderr: String)

    private companion object {

        /**
         * The value the caller delivered: a text that appears nowhere else, so a refusal
         * that carries it is a refusal that published the caller's own text.
         */
        private const val SECRET: String = "the-value-of-the-caller"

        /** A schema this build does not read, and that no product of the tree declares. */
        private const val OTHER_SCHEMA: String = "other.runinputs/7"

        /** A text that appears in the document and in no other place of the tree. */
        private const val MARKER: String = "a-marker-inside-the-document"

        /**
         * The FORM of the sentence of a refusal of the snapshot.
         *
         * The subject is what the refusal is ABOUT and the word is the rule the authority
         * declared; the detail is the sentence that says which rule it was.
         */
        private val SENTENCE: Regex = Regex(
            "^the snapshot of the parameters is refused: ([a-z0-9-]+) \\((.+)\\)$",
        )
    }
}
