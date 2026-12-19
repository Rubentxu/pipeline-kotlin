package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.SourceDescriptor
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironment
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome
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
 * The refusal of the parameters of a run, in the words the operator reads.
 *
 * ## The guarantee under trial
 *
 * That a run whose parameters are refused says WHY, on the stream the operator reads, and
 * answers with the exit the taxonomy declares for a request the product did not understand.
 *
 * Two facts travel with the refusal and the rows below ask for both: the NAME of the parameter
 * that was refused and the WORD of the rule that broke. And one fact does NOT travel: the VALUE
 * the caller delivered. The value is the caller's own text, and a refusal that echoed it would
 * publish it to whoever reads the refusal.
 *
 * ## Why the rows read the stderr of the PROCESS
 *
 * Because that is where the CLI writes a refusal: the branch that owns a run turns the refusal
 * into an exit code and prints nothing, so the words have to be on the stream BEFORE the
 * refusal unwinds, or the operator reads a code and no sentence at all.
 *
 * ## Why the word of the rule is read from the AUTHORITY
 *
 * Because a row that spells the word out by hand freezes that word and not the rule: the day
 * the authority renames it, the row would keep asking for the old one and would say nothing
 * about the refusal being wrong. The rows ask the authority that decided the refusal, and they
 * assert that its word reached the operator.
 *
 * ## Why the two routes are compared with EACH OTHER
 *
 * Because the guarantee is that they agree, and a row that froze one sentence would only
 * protect that sentence. The comparison replaces the three variable parts of each sentence —
 * the name, the word of the rule and the detail — with markers, and asks the two to be the
 * same sentence with the same shape. A route that answered in its own words would not survive
 * it.
 */
class ParameterRefusalTest {

    @Test
    fun `the refusal of a parameter the declaration does not declare is printed with its name and its rule`() {
        val declaration = listOf(ParameterSpec(name = "target", type = RunInputs.TYPE_STRING, required = false))
        val delivered = mapOf("undeclared" to SECRET)

        val (refused, stderr) = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refused.exit,
            "a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refused.exit.code, "the case of the taxonomy carries the code")
        assertTrue(stderr.contains(refused.exit.message), "the operator read no sentence: '$stderr'")
        assertTrue(stderr.contains("undeclared"), "the refusal does not name the parameter: '$stderr'")
        assertTrue(
            stderr.contains(declarationRefusal(declaration, delivered).reason),
            "the refusal does not carry the word of the rule: '$stderr'",
        )
        assertFalse(stderr.contains(SECRET), "the refusal echoed the value the caller delivered: '$stderr'")
    }

    @Test
    fun `the refusal of the export of a parameter is printed with the same contract`() {
        val declaration = listOf(ParameterSpec(name = "PATH", type = RunInputs.TYPE_STRING, required = false))
        val delivered = mapOf("PATH" to SECRET)

        val (refused, stderr) = capture {
            RunParameters.effective(delivered, pipeline(declaration))
        }

        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refused.exit,
            "a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refused.exit.code, "the case of the taxonomy carries the code")
        assertTrue(stderr.contains(refused.exit.message), "the operator read no sentence: '$stderr'")
        assertTrue(stderr.contains("PATH"), "the refusal does not name the parameter: '$stderr'")
        assertTrue(
            stderr.contains(environmentRefusal(delivered).reason),
            "the refusal does not carry the word of the rule: '$stderr'",
        )
        assertFalse(stderr.contains(SECRET), "the refusal echoed the value the caller delivered: '$stderr'")
    }

    @Test
    fun `the two routes that refuse the parameters say the same thing in the same shape`() {
        val declaration = listOf(ParameterSpec(name = "target", type = RunInputs.TYPE_STRING, required = false))
        val delivered = mapOf("undeclared" to SECRET)
        val (checked, checkedStderr) = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        val exported = listOf(ParameterSpec(name = "PATH", type = RunInputs.TYPE_STRING, required = false))
        val exportedValues = mapOf("PATH" to SECRET)
        val (exportedRefusal, exportedStderr) = capture {
            RunParameters.effective(exportedValues, pipeline(exported))
        }

        assertEquals(checked.exit.code, exportedRefusal.exit.code, "the two routes refused with two codes")
        val checkedRule = declarationRefusal(declaration, delivered)
        val exportedRule = environmentRefusal(exportedValues)
        assertEquals(
            shapeOf(checked.exit.message, "undeclared", checkedRule.reason, checkedRule.detail),
            shapeOf(exportedRefusal.exit.message, "PATH", exportedRule.reason, exportedRule.detail),
            "the two routes did not say the same thing in the same shape:\n" +
                "$checkedStderr:\n$exportedStderr",
        )
    }

    @Test
    fun `a run whose parameters came from two places is refused with a sentence`(@TempDir root: Path) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(
            snapshot,
            """{"schema":"pipelinek.runinputs/1","values":{"target":"$SECRET"}}""",
        )

        val (refused, stderr) = capture {
            RunParameters.of(
                flags(parameters = mapOf("target" to SECRET), runInputsPath = snapshot.toString()),
                emptyList(),
            )
        }

        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refused.exit,
            "a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refused.exit.code, "the case of the taxonomy carries the code")
        assertTrue(stderr.contains(refused.exit.message), "the operator read no sentence: '$stderr'")
        assertFalse(stderr.contains(SECRET), "the refusal echoed the value the caller delivered: '$stderr'")
    }

    /**
     * The refusal the authority that checks the values against the declaration gives.
     */
    private fun declarationRefusal(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
    ): RunInputsRefusal {
        val outcome = RunInputs.of(declaration, delivered)
        return assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
    }

    /**
     * The refusal the authority that exports the values to the environment gives.
     */
    private fun environmentRefusal(delivered: Map<String, String>): ParameterEnvironmentOutcome.Refused {
        val outcome = ParameterEnvironment.export(RunParameterValues.of(delivered))
        return assertInstanceOf(ParameterEnvironmentOutcome.Refused::class.java, outcome)
    }

    /**
     * The sentence with its three variable parts replaced by their MARKERS.
     *
     * The parts are replaced from the longest to the shortest, because a detail can carry the
     * name of the parameter and the name can appear inside the detail.
     */
    private fun shapeOf(message: String, name: String, reason: String, detail: String): String =
        message.replace(detail, "<detail>").replace(reason, "<rule>").replace(name, "<name>")

    /**
     * The refusal the call raised, and what the operator read while it was raised.
     *
     * The stream is the one the CLI writes to, and it is restored before the row ends.
     */
    private fun capture(block: () -> Unit): Pair<CommandRefused, String> {
        val bytes = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(bytes, true, Charsets.UTF_8.name()))
        try {
            block()
        } catch (refused: CommandRefused) {
            System.err.flush()
            return refused to bytes.toString(Charsets.UTF_8)
        } finally {
            System.setErr(original)
        }
        throw AssertionError("the call did not refuse the run")
    }

    /**
     * The pipeline that declares [parameters] and runs nothing.
     */
    private fun pipeline(parameters: List<ParameterSpec>): CompiledPipeline = CompiledPipeline(
        id = DefinitionId("definition-1"),
        source = SourceDescriptor("parameters.pipeline.kts", Digest("digest-1")),
        stages = emptyList(),
        parameters = parameters,
        pluginLockDigest = Digest("digest-1"),
    )

    /**
     * The flags of a run that delivers its values with the options.
     */
    private fun flags(
        parameters: Map<String, String> = emptyMap(),
        runInputsPath: String? = null,
    ): CliFlags = CliFlags(
        command = CliCommand.RUN,
        dbPath = null,
        durableRunPolicy = DurableRunPolicy.ReusePriorRun,
        scriptPath = "build.kts",
        runInputsPath = runInputsPath,
        parameters = parameters,
    )

    private companion object {

        /**
         * The value the caller delivered: a text that appears nowhere else, so a refusal that
         * carries it is a refusal that published the caller's own text.
         */
        private const val SECRET: String = "the-value-of-the-caller"
    }
}
