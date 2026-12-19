package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.SourceDescriptor
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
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
 * Three facts travel with the refusal and the rows below ask for all three: the NAME of the
 * parameter that was refused, the WORD of the rule that broke and the DETAIL that says which
 * rule it was. And one fact does NOT travel: the VALUE the caller delivered. The value is the
 * caller's own text, and a refusal that echoed it would publish it to whoever reads the refusal.
 *
 * ## Why the rows read the stderr of the PROCESS
 *
 * Because that is where the CLI writes a refusal: the branch that owns a run turns the refusal
 * into an exit code and prints nothing, so the words have to be on the stream BEFORE the
 * refusal unwinds, or the operator reads a code and no sentence at all.
 *
 * ## Why each route is exercised with TWO rules
 *
 * Because the word of the rule has to come from the AUTHORITY, and one rule is not enough to
 * say so: a product that memorised the word of the only rule exercised would pass a row that
 * asks for that word. Each route is therefore exercised with two rules of its own, and the
 * word each row asks for is the one the authority that decided THAT refusal declared. The
 * rules of the two cases of a route are different words, so the word of one cannot answer for
 * the other.
 *
 * ## Why the CONDITIONAL refusals have rows of their own
 *
 * Because a refusal of a CONDITION names a different parameter than the rest of the channel:
 * the parameter that DECLARES the condition is the one the operator has to fix, and the names
 * the condition READS are the subject of the sentence the authority writes, not the subject of
 * the refusal. A row that only exercised the refusals of a value would not say which of the two
 * names the sentence carries, and a mapping that swapped them would pass unnoticed.
 *
 * The cycle is the case with no parameter at all: it is a set of declarations that depend on
 * each other, and the refusal names none of them.
 *
 * ## Why the name is asserted as a FORM and not as a word
 *
 * Because the DETAIL of the authority repeats the name of the parameter, and a row that only
 * looked for the name would stay green with the name gone from the head of the sentence. The
 * rows ask for the head —the subject of the refusal— and for the rule and the detail in the
 * slots the sentence declares for them.
 *
 * ## Why the three routes are compared with EACH OTHER
 *
 * Because the guarantee is that they agree, and a row that froze one sentence would only
 * protect that sentence. The two routes that NAME a parameter are compared with each other
 * after the parts that differ are replaced by markers, and the third —the one whose refusal
 * names no parameter— is compared with them by the FORM of the sentence and by the exit it
 * means.
 *
 * ## What this does not freeze
 *
 * The detail of a refusal: it is the prose of the authority, and it changes when the authority
 * changes its prose. The word of the rule is not frozen either: it is read from the authority
 * on every row, so a rule that is renamed is renamed in the guard on the same day.
 */
class ParameterRefusalTest {

    @Test
    fun `the refusal of a parameter the declaration does not declare is printed with its name and its rule`() {
        val declaration = listOf(ParameterSpec(name = "target", type = RunInputs.TYPE_STRING, required = false))
        val delivered = mapOf("undeclared" to SECRET)
        val authority = declarationRefusal(declaration, delivered)

        val refusal = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertRefusal(refusal, name = "undeclared", authority = authority, value = SECRET)
    }

    @Test
    fun `the refusal of a value that does not fit the type of its parameter is printed with its name and its rule`() {
        // A second rule of the SAME route, with a word of its own: the word the first row asks
        // for cannot answer for this one.
        val declaration = listOf(ParameterSpec(name = "dryRun", type = RunInputs.TYPE_BOOLEAN, required = false))
        val delivered = mapOf("dryRun" to NOT_A_BOOLEAN)
        val authority = declarationRefusal(declaration, delivered)

        val refusal = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertRefusal(refusal, name = "dryRun", authority = authority, value = NOT_A_BOOLEAN)
    }

    @Test
    fun `the refusal of the export of a parameter is printed with the same contract`() {
        val declaration = listOf(ParameterSpec(name = "PATH", type = RunInputs.TYPE_STRING, required = false))
        val delivered = mapOf("PATH" to SECRET)
        val authority = environmentRefusal(delivered)

        val refusal = capture { RunParameters.effective(delivered, pipeline(declaration)) }

        assertRefusal(refusal, name = "PATH", authority = authority, value = SECRET)
    }

    @Test
    fun `the refusal of a value the environment cannot carry is printed with the same contract`() {
        // A second rule of the SAME route, with a word of its own: the word the first row asks
        // for cannot answer for this one.
        val declaration = listOf(ParameterSpec(name = "target", type = RunInputs.TYPE_STRING, required = false))
        val delivered = mapOf("target" to VALUE_WITH_A_NUL)
        val authority = environmentRefusal(delivered)

        val refusal = capture { RunParameters.effective(delivered, pipeline(declaration)) }

        assertRefusal(refusal, name = "target", authority = authority, value = VALUE_WITH_A_NUL)
    }

    @Test
    fun `the refusal of a condition that reads a parameter nobody declares names the parameter that declares it`() {
        // The condition of 'target' reads 'ghost', which the declaration does not declare.
        val declaration = listOf(
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                required = false,
                activeIf = equals("ghost", "yes"),
            ),
        )
        val delivered = mapOf("target" to SECRET)
        val authority = declarationRefusal(declaration, delivered)

        val refusal = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertRefusal(refusal, name = "target", authority = authority, value = SECRET)
    }

    @Test
    fun `the refusal of a comparison that can never relate its two sides names the parameter that declares it`() {
        // The condition of 'flagged' compares the text 'yes' with the boolean 'flag'.
        val declaration = listOf(
            ParameterSpec(name = "flag", type = RunInputs.TYPE_BOOLEAN, required = false),
            ParameterSpec(
                name = "flagged",
                type = RunInputs.TYPE_STRING,
                required = false,
                requiredIf = ParameterCondition.Comparison(
                    left = ParameterOperand.Literal("yes"),
                    operator = ParameterOperator.EQUALS,
                    right = ParameterOperand.Field("flag"),
                ),
            ),
        )
        val delivered = mapOf("flag" to SECRET)
        val authority = declarationRefusal(declaration, delivered)

        val refusal = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertRefusal(refusal, name = "flagged", authority = authority, value = SECRET)
    }

    @Test
    fun `the refusal of a cycle of conditions names no parameter`() {
        // 'first' and 'second' read each other: the cycle is a set of declarations and has no
        // single parameter to name.
        val declaration = listOf(
            ParameterSpec(
                name = "first",
                type = RunInputs.TYPE_STRING,
                required = false,
                activeIf = equals("second", "x"),
            ),
            ParameterSpec(
                name = "second",
                type = RunInputs.TYPE_STRING,
                required = false,
                activeIf = equals("first", "x"),
            ),
        )
        val delivered = mapOf("first" to SECRET)
        val authority = declarationRefusal(declaration, delivered)

        val refusal = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertRefusal(refusal, name = null, authority = authority, value = SECRET)
    }

    @Test
    fun `the refusal of a value delivered for an inactive parameter names that parameter`() {
        // The condition of 'dormant' does not hold over the value of 'gate', so 'dormant' is
        // not part of this run and the value delivered for it has nowhere to go.
        val declaration = listOf(
            ParameterSpec(
                name = "gate",
                type = RunInputs.TYPE_STRING,
                required = false,
                defaultValue = ParameterDefault.Text("off"),
            ),
            ParameterSpec(
                name = "dormant",
                type = RunInputs.TYPE_STRING,
                required = false,
                activeIf = equals("gate", "on"),
            ),
        )
        val delivered = mapOf("gate" to "off", "dormant" to SECRET)
        val authority = declarationRefusal(declaration, delivered)

        val refusal = capture { RunParameters.of(flags(parameters = delivered), declaration) }

        assertRefusal(refusal, name = "dormant", authority = authority, value = SECRET)
    }

    @Test
    fun `the three routes that refuse the parameters answer with the same form and the same exit`(
        @TempDir root: Path,
    ) {
        val declaration = listOf(ParameterSpec(name = "target", type = RunInputs.TYPE_STRING, required = false))
        val checked = capture {
            RunParameters.of(flags(parameters = mapOf("undeclared" to SECRET)), declaration)
        }

        val exported = listOf(ParameterSpec(name = "PATH", type = RunInputs.TYPE_STRING, required = false))
        val exportedRefusal = capture {
            RunParameters.effective(mapOf("PATH" to SECRET), pipeline(exported))
        }

        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"pipelinek.runinputs/1","values":{"target":"$SECRET"}}""")
        val twice = capture {
            RunParameters.of(
                flags(parameters = mapOf("target" to SECRET), runInputsPath = snapshot.toString()),
                emptyList(),
            )
        }

        val routes = listOf(
            "the declaration route" to checked,
            "the export route" to exportedRefusal,
            "the two-places route" to twice,
        )
        for ((route, refusal) in routes) {
            assertInstanceOf(
                CliExit.InvalidArgument::class.java,
                refusal.exit,
                "$route refused with another case of the taxonomy",
            )
            assertEquals(2, refusal.exit.code, "$route refused with another code")
            assertTrue(
                SENTENCE.matches(refusal.exit.message),
                "$route did not answer with the shared form: '${refusal.exit.message}'",
            )
            assertTrue(
                refusal.stderr.contains(refusal.exit.message),
                "$route was not printed: '${refusal.stderr}'",
            )
        }

        // The two routes that NAME a parameter answer with the SAME sentence around the name,
        // the word of the rule and the detail.
        assertEquals(
            shapeOf(checked.exit.message),
            shapeOf(exportedRefusal.exit.message),
            "the declaration route and the export route did not say the same thing in the same shape",
        )
        // And the third answers about the PARAMETERS of the run, naming no parameter: a refusal
        // that has no parameter of its own must not borrow one.
        assertFalse(
            headOf(twice.exit.message).contains('\''),
            "the two-places route named a parameter it is not about: '${twice.exit.message}'",
        )
    }

    @Test
    fun `a run whose parameters came from two places is refused with a sentence`(@TempDir root: Path) {
        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"pipelinek.runinputs/1","values":{"target":"$SECRET"}}""")

        val refusal = capture {
            RunParameters.of(
                flags(parameters = mapOf("target" to SECRET), runInputsPath = snapshot.toString()),
                emptyList(),
            )
        }

        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refusal.exit,
            "a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refusal.exit.code, "the case of the taxonomy carries the code")
        assertTrue(
            refusal.stderr.contains(refusal.exit.message),
            "the operator read no sentence: '${refusal.stderr}'",
        )
        val sentence = partsOf(refusal.exit.message)
        assertEquals(
            "parameters of the run",
            sentence.groupValues[1],
            "the refusal does not talk about the parameters of the run: '${refusal.exit.message}'",
        )
        assertFalse(
            refusal.stderr.contains(SECRET),
            "the refusal echoed the value the caller delivered: '${refusal.stderr}'",
        )
    }

    /**
     * The refusal the operator read, and the facts it has to carry.
     *
     * The facts are the ones the guarantee names: the operator READ the sentence, the sentence
     * is ABOUT the parameter, and it carries the WORD and the DETAIL that the authority that
     * decided the refusal declared — and NOT the value the caller delivered.
     */
    private fun assertRefusal(
        refusal: Refusal,
        name: String?,
        authority: Authority,
        value: String,
    ) {
        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refusal.exit,
            "a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refusal.exit.code, "the case of the taxonomy carries the code")
        assertTrue(
            refusal.stderr.contains(refusal.exit.message),
            "the operator read no sentence: '${refusal.stderr}'",
        )
        val sentence = partsOf(refusal.exit.message)
        assertEquals(
            if (name == null) "parameters of the run" else "parameter '$name'",
            sentence.groupValues[1],
            "the sentence does not talk about what the refusal is about: '${refusal.exit.message}'",
        )
        assertEquals(
            authority.reason,
            sentence.groupValues[3],
            "the sentence does not carry the word of the rule the authority declared",
        )
        assertEquals(
            authority.detail,
            sentence.groupValues[4],
            "the sentence does not carry the detail the authority declared",
        )
        assertFalse(
            refusal.stderr.contains(value),
            "the refusal echoed the value the caller delivered: '${refusal.stderr}'",
        )
    }

    /**
     * The condition that holds when the parameter [field] carries the text [value].
     */
    private fun equals(field: String, value: String): ParameterCondition =
        ParameterCondition.Comparison(
            left = ParameterOperand.Field(field),
            operator = ParameterOperator.EQUALS,
            right = ParameterOperand.Literal(value),
        )

    /**
     * The refusal the authority that checks the values against the declaration gives.
     */
    private fun declarationRefusal(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
    ): Authority {
        val outcome = RunInputs.of(declaration, delivered)
        val refusal = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
        return Authority(refusal.reason, refusal.detail)
    }

    /**
     * The refusal the authority that exports the values to the environment gives.
     */
    private fun environmentRefusal(delivered: Map<String, String>): Authority {
        val outcome = ParameterEnvironment.export(RunParameterValues.of(delivered))
        val refusal = assertInstanceOf(ParameterEnvironmentOutcome.Refused::class.java, outcome)
        return Authority(refusal.reason, refusal.detail)
    }

    /**
     * The WORD and the DETAIL that the authority that decided a refusal declared.
     */
    private data class Authority(val reason: String, val detail: String)

    /**
     * The refusal a route gave, and what the operator read while it was raised.
     */
    private data class Refusal(val exit: CliExit, val stderr: String)

    /**
     * The sentence with the parts that differ from route to route replaced by their MARKERS.
     *
     * The name of the parameter, the word of the rule and the detail are what each route fills
     * in; what the routes have to share is the sentence around them.
     */
    private fun shapeOf(message: String): String {
        val sentence = partsOf(message)
        return message
            .replace(sentence.groupValues[4], "<detail>")
            .replace(sentence.groupValues[3], "<rule>")
            .replace("the " + sentence.groupValues[1], "<subject>")
    }

    /**
     * The parts of the sentence of a refusal: the subject, the verb, the rule and the detail.
     *
     * A sentence that is not of that form is not the sentence of a refusal, and the row that
     * asks for it says so instead of reading a part that does not exist.
     */
    private fun partsOf(message: String): MatchResult =
        requireNotNull(SENTENCE.matchEntire(message)) {
            "the sentence does not have the form of a refusal: '$message'"
        }

    /**
     * The subject of the sentence: what the refusal is ABOUT.
     */
    private fun headOf(message: String): String = message.substringBefore(" refused:")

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

        /** A value that does not fit the type of a boolean parameter. */
        private const val NOT_A_BOOLEAN: String = "not-a-boolean-at-all"

        /**
         * A value the environment of the steps cannot carry: a launcher cannot hand a NUL to a
         * process.
         */
        private const val VALUE_WITH_A_NUL: String = "a-value-with-a-nul\u0000-inside"

        /**
         * The FORM of the sentence of a refusal.
         *
         * The subject is what the refusal is ABOUT —the parameter it names, or the parameters
         * of the run when it names none— and the word is the rule the authority declared and
         * the detail is the sentence that says which rule it was. The form is what the three
         * routes share; the subject and the words are what each route fills in.
         */
        private val SENTENCE: Regex = Regex(
            "^the (parameter '[^']+'|parameters of the run) (is|are) refused: " +
                "([a-z0-9-]+) \\((.+)\\)$",
        )
    }
}
