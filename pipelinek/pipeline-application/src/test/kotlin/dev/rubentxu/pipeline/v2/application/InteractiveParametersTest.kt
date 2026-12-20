package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.FormDescriptor
import dev.rubentxu.pipeline.v2.domain.FormField
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.dsl.ParameterDescription
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * The interactive session of a run, in the words the operator reads.
 *
 * ## The guarantee under trial
 *
 * That the session asks the parameters the ENGINE asks for, and nothing else: the judge
 * decides which parameter is missing, the session asks for that one, and the value that was
 * typed is judged by the same judge a run applies.
 *
 * ## Why the rows assert the FORM and not the sentences
 *
 * Because a prompt is a RENDERING of the descriptor, and a rendering that was frozen would
 * protect the text of a prompt instead of the fact that the prompt comes from the
 * descriptor. The rows therefore ask for the VALUES the descriptor carries — the label of a
 * field, the explanation of a parameter, the texts it accepts — and for the NAMES of the
 * parameters the session asked for.
 *
 * ## Why the word of a rule is READ and not written
 *
 * Because the word is the authority's: the judge declares it, the session carries it, and a
 * row that froze the word would protect the spelling of a rule instead of the rule.
 *
 * The word that is read is never blank: a blank word carries no information and every text
 * holds one, so a row that compares with one would hold whatever the refusal printed and
 * would prove nothing about the rule that broke.
 */
class InteractiveParametersTest {

    @Test
    fun `the prompt is rendered from the descriptor and not from the declaration`() {
        val declaration = listOf(text("target", description = "the artifact to build"))
        val form = FormDescriptor(fields = listOf(FormField(name = "target", label = "Build target")))

        val prompt = ParameterPrompts.of(ParameterDescription.of(declaration, form)).single()

        // The label lives ONLY in the form: the declaration does not carry it, so a prompt
        // that shows it can only have read it in the descriptor.
        assertEquals("Build target", prompt.label)
        assertEquals("the artifact to build", prompt.description)
        assertTrue(
            prompt.line().contains("Build target"),
            "the prompt does not show the label of the field: '${prompt.line()}'",
        )
        assertTrue(
            prompt.line().contains("the artifact to build"),
            "the prompt does not show the explanation of the parameter: '${prompt.line()}'",
        )
        assertTrue(
            prompt.line().contains("target"),
            "the prompt does not name the parameter: '${prompt.line()}'",
        )
    }

    @Test
    fun `the texts a parameter accepts are the ones the descriptor names`() {
        val declaration = listOf(
            ParameterSpec(
                name = "mode",
                type = RunInputs.TYPE_CHOICE,
                choices = listOf("fast", "slow"),
            ),
        )

        val prompt = ParameterPrompts.of(ParameterDescription.of(declaration)).single()

        assertEquals(listOf("fast", "slow"), prompt.texts)
        assertTrue(
            prompt.line().contains("fast") && prompt.line().contains("slow"),
            "the prompt does not name the texts the parameter accepts: '${prompt.line()}'",
        )
    }

    @Test
    fun `a parameter that is not part of the run is not asked`() {
        val declaration = listOf(
            text("mode"),
            text("token", activeIf = equalsField("mode", "remote")),
        )
        val answers = ScriptedAnswers(mapOf("mode" to "local"))

        val values = InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptorOf(declaration),
            delivered = emptyMap(),
            source = answers,
        )

        assertEquals(
            listOf("mode"),
            answers.asked,
            "the session asked for a parameter that is not part of the run",
        )
        assertEquals(mapOf("mode" to "local"), values)
    }

    @Test
    fun `a parameter whose obligation depends on a condition is asked when the condition holds`() {
        val declaration = listOf(
            text("mode"),
            text("token", requiredIf = equalsField("mode", "remote")),
        )
        val answers = ScriptedAnswers(mapOf("mode" to "remote", "token" to "the-secret"))

        val values = InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptorOf(declaration),
            delivered = emptyMap(),
            source = answers,
        )

        assertEquals(
            listOf("mode", "token"),
            answers.asked,
            "the session did not ask for the parameter whose obligation holds",
        )
        assertEquals("the-secret", values["token"])
    }

    @Test
    fun `a parameter whose obligation does not hold is not asked`() {
        val declaration = listOf(
            text("mode"),
            text("token", requiredIf = equalsField("mode", "remote")),
        )
        val answers = ScriptedAnswers(mapOf("mode" to "local"))

        InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptorOf(declaration),
            delivered = emptyMap(),
            source = answers,
        )

        assertEquals(
            listOf("mode"),
            answers.asked,
            "the session asked for a parameter whose obligation does not hold",
        )
    }

    @Test
    fun `the value that was typed is judged by the judge of the parameters`() {
        val declaration = listOf(ParameterSpec(name = "verbose", type = RunInputs.TYPE_BOOLEAN))
        val answers = ScriptedAnswers(mapOf("verbose" to "yes"))
        val word = declaredWord(
            RunInputsRefusal.TheValueHasTheWrongType("verbose", RunInputs.TYPE_BOOLEAN),
        )

        val refusal = capture {
            InteractiveParameters.answer(
                declaration = declaration,
                descriptor = descriptorOf(declaration),
                delivered = emptyMap(),
                source = answers,
            )
        }

        assertEquals(
            listOf("verbose"),
            answers.asked,
            "the session did not ask for the parameter",
        )
        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refusal.exit,
            "a value the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refusal.exit.code, "the case of the taxonomy carries the code")
        assertTrue(
            refusal.exit.message.contains(word),
            "the refusal does not carry the word of the judge: '${refusal.exit.message}'",
        )
    }

    @Test
    fun `an invocation with no terminal never asks and fails with a stable reason`() {
        val declaration = listOf(text("target"))
        val terminal = ScriptedTerminal(available = false)

        val refusal = capture {
            InteractiveParameters.answer(
                declaration = declaration,
                descriptor = descriptorOf(declaration),
                delivered = emptyMap(),
                source = TerminalParameterAnswers(terminal),
            )
        }

        assertTrue(
            terminal.shown.isEmpty(),
            "the invocation asked a question nobody could answer: ${terminal.shown}",
        )
        assertEquals(
            InteractiveRefusal.NoTerminal.reason,
            wordOf(refusal.exit.message),
            "the refusal does not carry the word of the rule",
        )
        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refusal.exit,
            "an invocation that cannot ask is a request the product did not understand",
        )
        assertEquals(2, refusal.exit.code, "the case of the taxonomy carries the code")
        assertTrue(
            SENTENCE.matches(refusal.exit.message),
            "the refusal does not have the form the CLI answers with: '${refusal.exit.message}'",
        )
    }

    @Test
    fun `the terminal that can answer is asked once and its answer is the value of the parameter`() {
        val declaration = listOf(text("target"))
        val terminal = ScriptedTerminal(available = true, lines = listOf("dist.tar.gz"))

        val values = InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptorOf(declaration),
            delivered = emptyMap(),
            source = TerminalParameterAnswers(terminal),
        )

        assertEquals(
            1,
            terminal.shown.size,
            "the terminal was not asked exactly once: ${terminal.shown}",
        )
        assertTrue(
            terminal.shown.single().contains("target"),
            "the question does not name the parameter it is about: ${terminal.shown}",
        )
        assertEquals(
            mapOf("target" to "dist.tar.gz"),
            values,
            "the answer of the terminal did not become the value of the parameter",
        )
    }

    @Test
    fun `the values a file delivers are the same result as the values that were typed`() {
        val declaration = listOf(text("target"))
        val descriptor = descriptorOf(declaration)

        val typed = InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptor,
            delivered = emptyMap(),
            source = ScriptedAnswers(mapOf("target" to "dist.tar.gz")),
        )
        val delivered = ScriptedAnswers(emptyMap())
        val fromFile = InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptor,
            delivered = mapOf("target" to "dist.tar.gz"),
            source = delivered,
        )

        assertEquals(typed, fromFile, "the file and the typing did not produce the same values")
        assertTrue(
            delivered.asked.isEmpty(),
            "the session asked a question the file had already answered: ${delivered.asked}",
        )
    }

    @Test
    fun `a declaration that no provider can answer is refused with the word of the engine`() {
        val declaration = listOf(
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                options = dev.rubentxu.pipeline.v2.domain.ParameterOptionSource(
                    providerId = "git",
                    dependencies = emptyList(),
                ),
            ),
        )
        val answers = ScriptedAnswers(mapOf("branch" to "main"))

        val refusal = capture {
            InteractiveParameters.answer(
                declaration = declaration,
                descriptor = descriptorOf(declaration),
                delivered = emptyMap(),
                source = answers,
            )
        }

        assertTrue(
            answers.asked.isEmpty(),
            "the session asked for a value nobody can offer: ${answers.asked}",
        )
        // The word is READ from the authority that declares it: a row that froze the
        // spelling of the rule would protect the spelling instead of the rule.
        val word = declaredWord(OptionRefusal.TheProviderIsNotAuthorized("branch", "git"))
        assertTrue(
            refusal.exit.message.contains(word),
            "the refusal does not carry the word of the engine: '${refusal.exit.message}'",
        )
    }

    /**
     * The descriptor the engine publishes for a declaration.
     */
    private fun descriptorOf(declaration: List<ParameterSpec>) =
        ParameterDescription.of(declaration)

    /**
     * A parameter that accepts any text.
     */
    private fun text(
        name: String,
        description: String? = null,
        activeIf: ParameterCondition? = null,
        requiredIf: ParameterCondition? = null,
    ): ParameterSpec = ParameterSpec(
        name = name,
        type = RunInputs.TYPE_STRING,
        required = true,
        description = description,
        activeIf = activeIf,
        requiredIf = requiredIf,
    )

    /**
     * The condition that holds when a parameter carries a text.
     */
    private fun equalsField(name: String, text: String): ParameterCondition =
        ParameterCondition.Comparison(
            left = ParameterOperand.Field(name),
            operator = ParameterOperator.EQUALS,
            right = ParameterOperand.Literal(text),
        )

    /**
     * The source that answers the prompts of the session with the answers of the test.
     */
    private class ScriptedAnswers(
        private val answers: Map<String, String>,
    ) : ParameterAnswerSource {
        /** The names of the parameters the session asked for, in the order it asked. */
        val asked: MutableList<String> = mutableListOf()

        override fun answer(prompt: ParameterPrompt): String? {
            asked += prompt.name
            return answers[prompt.name]
        }
    }

    /**
     * The terminal of an invocation, with the questions it was shown.
     */
    private class ScriptedTerminal(
        override val available: Boolean,
        private val lines: List<String> = emptyList(),
    ) : ParameterTerminal {
        /** The questions the terminal was shown, in the order it was shown them. */
        val shown: MutableList<String> = mutableListOf()

        private var next: Int = 0

        override fun show(line: String) {
            shown += line
        }

        override fun read(): String? = lines.getOrNull(next++)
    }

    /**
     * The refusal the operator read, and the facts it has to carry.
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
     * The WORD of the rule the refusal carries.
     */
    private fun wordOf(message: String): String =
        requireNotNull(SENTENCE.matchEntire(message)) {
            "the refusal does not have the form of a refusal: '$message'"
        }.groupValues[3]

    /**
     * The WORD the authority declared for a refusal, read on every run.
     *
     * The word belongs to the authority: the judge declares it and the refusal carries it, so
     * a row that froze the word would protect the spelling of a rule instead of the rule.
     * That is why the word is READ here and not written in the row.
     *
     * The word it hands back is never blank. A blank word carries no information and every
     * text holds one, so a row that compares with one would hold whatever the refusal
     * printed and would prove nothing about the rule that broke: the helper refuses to hand
     * back a word it cannot compare with.
     */
    private fun declaredWord(authority: RunInputsRefusal): String = declaredWord(authority.reason)

    /**
     * The WORD the authority declared for a refusal, read on every run.
     *
     * The refusals of the options live in another hierarchy than the refusals of the
     * declaration, and the word they declare is read and demanded in the same way.
     */
    private fun declaredWord(authority: OptionRefusal): String = declaredWord(authority.reason)

    /**
     * The WORD an authority declared, and never a blank one.
     *
     * The word carries at least one character that is not a blank. A word made only of
     * blanks is carried by the text of every refusal, so a row that compares with one would
     * hold whatever the refusal printed and would prove nothing about the rule that broke.
     */
    private fun declaredWord(reason: String): String {
        assertTrue(
            reason.isNotBlank(),
            "the authority declared a blank word: the row would hold whatever the refusal printed",
        )
        return reason
    }

    /**
     * A refusal and the words the operator read.
     */
    private data class Refusal(val exit: CliExit, val stderr: String)

    private companion object {
        /**
         * The form the CLI answers a refusal with: the subject, the word of the rule and the
         * detail that says which rule it was.
         */
        private val SENTENCE: Regex = Regex(
            "^the (parameter '[^']+'|parameters of the run|snapshot of the parameters) " +
                "(is|are) refused: ([a-z0-9-]+) \\((.+)\\)$",
        )
    }
}
