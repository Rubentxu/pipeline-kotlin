package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.SourceDescriptor
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.domain.option.OptionResolution
import dev.rubentxu.pipeline.v2.domain.option.OptionResolver
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.dsl.OptionParameters
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironment
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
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
 * ## Why every rule that names a parameter is asked twice
 *
 * Because a sentence that carried a name MEMORISED per rule would pass a row that asks for
 * the name that rule refused once: the memorised name is the name of that row. Every rule
 * that names a parameter is therefore asked with two different names, and the sentence has
 * to carry the name of the refusal it is about.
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
 * ## Why the routes that refuse the parameters are compared with EACH OTHER
 *
 * Because the guarantee is that they agree, and a row that froze one sentence would only
 * protect that sentence. The routes that NAME a parameter —the declaration, the export and
 * the options— are compared with each other after the parts that differ are replaced by
 * markers, and the routes that name none are compared with them by the FORM of the sentence
 * and by the exit it means.
 *
 * ## Why the carrier refuses in more ways than the routes row exercises
 *
 * Because the carrier refuses the interactive session and the description of the script too,
 * and neither of them names a parameter: they answer with the subject of the run. A route
 * that names no parameter cannot join a comparison about the subject that names one, so the
 * comparison is about the routes that name a parameter and not about every refusal of the
 * carrier. The rule that says which route belongs in it is the one the KDoc of the carrier
 * states, and the row that carries it declares which routes it exercises.
 *
 * ## Why the FORM of a route keeps the WORDS of its subject
 *
 * Because the subject is what the refusal is ABOUT, and a marker that hid it would hide the
 * difference between the routes that name a parameter and the routes that do not: a route that
 * started naming the snapshot, or the parameters of the run, in the place of the parameter it
 * refuses would answer with the same marker and pass. The form masks the NAME the subject
 * carries —the part that differs from route to route— and keeps the words that say what the
 * refusal is about, so two routes share a form only when they say the same thing in the same
 * shape.
 *
 * ## Why every route that names a parameter answers with the WORDS its authority declared
 *
 * Because the FORM of a sentence masks the word of the rule and the detail, and a route that
 * carried a DIFFERENT prose would answer with the same form and pass. Every route that names
 * a parameter is therefore asked with the word and the detail its own authority declared: the
 * declaration and the export by the rows that refuse them, the options by the row that
 * compares the routes, and the snapshot by the rows of the reader that read it.
 *
 * ## What this does not freeze
 *
 * The detail of a refusal: it is the prose of the authority, and it changes when the authority
 * changes its prose. The word of the rule is not frozen either: it is read from the authority
 * on every row, so a rule that is renamed is renamed in the guard on the same day. And the
 * prose of the sentence is not frozen either: what the routes have to share is its FORM, and
 * the prose of the authority fills the slots of that form.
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

    /**
     * Every refusal that names a parameter names the one the authority refused.
     *
     * The rows below are the refusals that NAME a parameter, and every rule among them is
     * asked twice with two different names. A sentence that carried a name MEMORISED per
     * rule would pass a single row of each rule — the memorised name is the name that row
     * asks for — and two rows with two names leave the memorised name without a row to
     * answer for it.
     *
     * Every row is exercised through the authority that refuses: the word of the rule and
     * the detail the sentence carries are read from it, and the name is the one the refusal
     * carries.
     */
    @Test
    fun `every refusal that names a parameter names the one the authority refused`() {
        val rows = namedRefusals()

        // Every row runs even when another one breaks: a guard that stops at the first
        // broken row hides the rest of what the same defect breaks.
        assertAll(
            "the refusals that name a parameter",
            rows.map { row ->
                Executable {
                    val authority = declarationRefusal(row.declaration, row.delivered)
                    val refusal = capture {
                        RunParameters.of(flags(parameters = row.delivered), row.declaration)
                    }

                    assertRefusal(
                        refusal,
                        name = row.name,
                        authority = authority,
                        value = row.value,
                        subject = "the row of '${row.name}'",
                    )
                }
            },
        )
    }

    /**
     * The routes that refuse the parameters of a run answer with the same form.
     *
     * ## What this row exercises
     *
     * The routes that refuse the PARAMETERS of a run: the declaration, the export, the
     * options, the two places and the snapshot. The carrier refuses in more ways than that —
     * the interactive session and the description of the script are refusals of something
     * else— and those are not exercised here.
     *
     * ## Why the routes that are left out are not in the comparison
     *
     * Because they name no parameter: they answer with the subject of the run or with the
     * subject of the snapshot, and a route that names none cannot join a comparison about the
     * subject that names one. A route that DOES name a parameter has to enter it: that is the
     * rule the KDoc of the carrier states, and it is what says which route belongs here.
     *
     * ## Why the options route answers with the WORDS its authority declared
     *
     * Because the form masks the word of the rule and the detail, and a route that carried a
     * DIFFERENT prose would answer with the same form and pass. The options route is tied to
     * its authority the way the declaration and the snapshot are tied to theirs: the row asks
     * the authority that refused the same question the route asked it, and compares the word
     * and the detail in the SLOTS the sentence declares for them. The word is asked for in its
     * slot and not by presence, so a sentence that carried the word anywhere else —in the
     * detail, say— does not answer for it.
     *
     * ## What the row asserts
     *
     * That every route it exercises answers with the FORM of a refusal —the subject, the
     * verb, the word of the rule and the detail— and with the same exit; that the routes that
     * name a parameter answer with the SAME form among themselves, after the parts that
     * differ are replaced by markers; that the options route answers with the word and the
     * detail the authority that refused them declared; and that the routes it exercises and
     * that name none do not borrow the name of a parameter.
     */
    @Test
    fun `the routes that name a parameter answer with the same form and the same exit, and the ones that name none do not borrow a parameter`(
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

        val withOptions = listOf(
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                options = ParameterOptionSource(providerId = "git-repository"),
            ),
        )
        val optionsValues = mapOf("branch" to "main")
        val refusedOptions = capture {
            RunParameters.of(optionsValues, withOptions, OptionProviderRegistry.EMPTY)
        }

        val snapshot = root.resolve("run-inputs.json")
        Files.writeString(snapshot, """{"schema":"pipelinek.runinputs/1","values":{"target":"$SECRET"}}""")
        val twice = capture {
            RunParameters.of(
                flags(parameters = mapOf("target" to SECRET), runInputsPath = snapshot.toString()),
                emptyList(),
            )
        }

        val absent = root.resolve("absent.json")
        val unreadable = capture {
            RunInputsReader.read(absent.toString())
        }

        val routes = listOf(
            "the declaration route" to checked,
            "the export route" to exportedRefusal,
            "the options route" to refusedOptions,
            "the two-places route" to twice,
            "the snapshot route" to unreadable,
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

        // The options route refused the OPTIONS: the word of the rule and the detail it
        // carries are the ones the authority that refused them declared, read from that
        // authority and never written here. The word is asked for in the SLOT the sentence
        // declares for it, so a sentence that carried it anywhere else does not answer for it.
        val optionsAuthority = optionsRefusal(withOptions, optionsValues, OptionProviderRegistry.EMPTY)
        val optionsSentence = partsOf(refusedOptions.exit.message)
        assertEquals(
            optionsAuthority.reason,
            optionsSentence.groupValues[3],
            "the options route did not answer with the rule that refused it: '${refusedOptions.exit.message}'",
        )
        assertEquals(
            optionsAuthority.detail,
            optionsSentence.groupValues[4],
            "the options route did not answer with the detail that refused it: '${refusedOptions.exit.message}'",
        )

        // The three routes that NAME a parameter answer with the SAME form: the subject with
        // the name masked, the verb, and the word of the rule and the detail in their slots.
        // The form is derived from each sentence and compared BETWEEN the routes, so a route
        // that changed the subject it names is told so by the others.
        val thatNameAParameter = listOf(
            "the declaration route" to checked,
            "the export route" to exportedRefusal,
            "the options route" to refusedOptions,
        )
        val forms = thatNameAParameter.map { (route, refusal) -> route to formOf(refusal.exit.message) }
        val (firstRoute, firstForm) = forms.first()
        for ((route, form) in forms.drop(1)) {
            assertEquals(
                firstForm,
                form,
                "$route did not answer in the same form as $firstRoute",
            )
        }

        // And the two routes that name NO parameter must not borrow one: a refusal that has
        // no parameter of its own answers about the parameters of the run or about the
        // snapshot, and never about a parameter it is not refusing.
        for ((route, refusal) in listOf("the two-places route" to twice, "the snapshot route" to unreadable)) {
            assertFalse(
                headOf(refusal.exit.message).contains('\''),
                "$route named a parameter it is not about: '${refusal.exit.message}'",
            )
        }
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
        subject: String = "",
    ) {
        val prefix = if (subject.isEmpty()) "" else "$subject: "
        assertInstanceOf(
            CliExit.InvalidArgument::class.java,
            refusal.exit,
            "${prefix}a request the product did not understand is the invalid-argument case",
        )
        assertEquals(2, refusal.exit.code, "${prefix}the case of the taxonomy carries the code")
        assertTrue(
            refusal.stderr.contains(refusal.exit.message),
            "${prefix}the operator read no sentence: '${refusal.stderr}'",
        )
        val sentence = partsOf(refusal.exit.message)
        assertEquals(
            if (name == null) "parameters of the run" else "parameter '$name'",
            sentence.groupValues[1],
            "${prefix}the sentence does not talk about what the refusal is about: '${refusal.exit.message}'",
        )
        assertEquals(
            authority.reason,
            sentence.groupValues[3],
            "${prefix}the sentence does not carry the word of the rule the authority declared",
        )
        assertEquals(
            authority.detail,
            sentence.groupValues[4],
            "${prefix}the sentence does not carry the detail the authority declared",
        )
        assertFalse(
            refusal.stderr.contains(value),
            "${prefix}the refusal echoed the value the caller delivered: '${refusal.stderr}'",
        )
    }

    /**
     * The refusals that NAME a parameter, one row per name the authority refused.
     *
     * The rows are grouped by the theme of the rule they break, and every rule among them
     * is asked twice with two different names.
     */
    private fun namedRefusals(): List<NamedRefusal> =
        refusalsOfDeliveredNames() +
            refusalsOfUnknownParameters() +
            refusalsOfValues() +
            refusalsOfDeclarations() +
            refusalsOfConditions()

    /**
     * The refusals of a NAME the caller delivered that the product may not accept.
     *
     * The name the caller delivered is the subject of the refusal: the one that is not the
     * shape of a name, and the one that begins with a prefix the product owns.
     */
    private fun refusalsOfDeliveredNames(): List<NamedRefusal> = listOf(
        // A name that begins with a digit is not the shape of a name.
        NamedRefusal(
            declaration = listOf(optional("target")),
            delivered = mapOf("9mal" to SECRET),
            name = "9mal",
            value = SECRET,
        ),
        // A name that carries a dash is not the shape of a name either.
        NamedRefusal(
            declaration = listOf(optional("target")),
            delivered = mapOf("with-dash" to SECRET),
            name = "with-dash",
            value = SECRET,
        ),
        // A name that begins with a prefix the product owns.
        NamedRefusal(
            declaration = listOf(optional("target")),
            delivered = mapOf("PIPELINE_TARGET" to SECRET),
            name = "PIPELINE_TARGET",
            value = SECRET,
        ),
        // A name that begins with another one of those prefixes.
        NamedRefusal(
            declaration = listOf(optional("target")),
            delivered = mapOf("DURABLE_SH_STATE" to SECRET),
            name = "DURABLE_SH_STATE",
            value = SECRET,
        ),
    )

    /**
     * The refusals of a parameter the declaration does not declare, and of one it requires.
     *
     * The first rule names the parameter the caller delivered that the declaration does
     * not know, and the second names the parameter the declaration requires and nobody
     * delivered.
     */
    private fun refusalsOfUnknownParameters(): List<NamedRefusal> = listOf(
        // A name the declaration does not declare.
        NamedRefusal(
            declaration = listOf(optional("target")),
            delivered = mapOf("stranger" to SECRET),
            name = "stranger",
            value = SECRET,
        ),
        // Another name the declaration does not declare.
        NamedRefusal(
            declaration = listOf(optional("target")),
            delivered = mapOf("outsider" to SECRET),
            name = "outsider",
            value = SECRET,
        ),
        // A parameter the declaration requires and nobody delivered.
        NamedRefusal(
            declaration = listOf(mandatory("needed"), optional("sibling")),
            delivered = mapOf("sibling" to SECRET),
            name = "needed",
            value = SECRET,
        ),
        // Another parameter the declaration requires, and nobody delivered.
        NamedRefusal(
            declaration = listOf(mandatory("essential"), optional("companion")),
            delivered = mapOf("companion" to SECRET),
            name = "essential",
            value = SECRET,
        ),
    )

    /**
     * The refusals of a VALUE the caller delivered that the declaration does not accept.
     *
     * The first rule names the parameter whose value does not fit the type it declares,
     * and the second names the parameter whose value does not satisfy the constraint it
     * declares.
     */
    private fun refusalsOfValues(): List<NamedRefusal> = listOf(
        // A value that does not fit the type of its parameter.
        NamedRefusal(
            declaration = listOf(optional("verbose", RunInputs.TYPE_BOOLEAN)),
            delivered = mapOf("verbose" to NOT_A_BOOLEAN),
            name = "verbose",
            value = NOT_A_BOOLEAN,
        ),
        // Another value that does not fit the type of its parameter.
        NamedRefusal(
            declaration = listOf(optional("noisy", RunInputs.TYPE_BOOLEAN)),
            delivered = mapOf("noisy" to NOT_A_BOOLEAN),
            name = "noisy",
            value = NOT_A_BOOLEAN,
        ),
        // A value shorter than the length the declaration states.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "label",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    constraints = ParameterConstraints(minLength = 5),
                ),
            ),
            delivered = mapOf("label" to "abc"),
            name = "label",
            value = "abc",
        ),
        // A value outside the closed set the declaration states.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "code",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    constraints = ParameterConstraints(allowedValues = listOf("alpha", "beta")),
                ),
            ),
            delivered = mapOf("code" to "gamma"),
            name = "code",
            value = "gamma",
        ),
    )

    /**
     * The refusals of a DECLARATION that the product cannot check against.
     *
     * The first rule names the parameter whose constraint does not apply to it, and the
     * second names the parameter whose default breaks the constraint it declares.
     */
    private fun refusalsOfDeclarations(): List<NamedRefusal> = listOf(
        // A length range whose lower bound is above its upper bound.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "bounded",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    constraints = ParameterConstraints(minLength = 5, maxLength = 2),
                ),
            ),
            delivered = mapOf("bounded" to SECRET),
            name = "bounded",
            value = SECRET,
        ),
        // A closed set that accepts no text at all.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "listed",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    constraints = ParameterConstraints(allowedValues = emptyList()),
                ),
            ),
            delivered = mapOf("listed" to SECRET),
            name = "listed",
            value = SECRET,
        ),
        // A default shorter than the length the same declaration states.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "tagged",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    defaultValue = ParameterDefault.Text("ab"),
                    constraints = ParameterConstraints(minLength = 4),
                ),
            ),
            delivered = mapOf("tagged" to SECRET),
            name = "tagged",
            value = SECRET,
        ),
        // A default longer than the length the same declaration states.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "capped",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    defaultValue = ParameterDefault.Text("abcd"),
                    constraints = ParameterConstraints(maxLength = 2),
                ),
            ),
            delivered = mapOf("capped" to SECRET),
            name = "capped",
            value = SECRET,
        ),
    )

    /**
     * The refusals of a CONDITION that cannot be interpreted, and of a parameter that is
     * not part of the run.
     *
     * The three conditional rules name the parameter that DECLARES the condition, and the
     * last one names the parameter the condition keeps out of the run.
     */
    private fun refusalsOfConditions(): List<NamedRefusal> = listOf(
        // A condition that reads a parameter the declaration does not declare.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "selector",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    activeIf = equals("phantom", "x"),
                ),
            ),
            delivered = mapOf("selector" to SECRET),
            name = "selector",
            value = SECRET,
        ),
        // Another condition that reads a parameter the declaration does not declare.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "switcher",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    activeIf = equals("shadow", "x"),
                ),
            ),
            delivered = mapOf("switcher" to SECRET),
            name = "switcher",
            value = SECRET,
        ),
        // A comparison of a text with a boolean, which can never relate its two sides.
        NamedRefusal(
            declaration = listOf(
                optional("toggle", RunInputs.TYPE_BOOLEAN),
                ParameterSpec(
                    name = "labelled",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    activeIf = ParameterCondition.Comparison(
                        left = ParameterOperand.Literal("yes"),
                        operator = ParameterOperator.EQUALS,
                        right = ParameterOperand.Field("toggle"),
                    ),
                ),
            ),
            delivered = mapOf("labelled" to SECRET),
            name = "labelled",
            value = SECRET,
        ),
        // A comparison of a text with a closed set it does not belong to.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "lever",
                    type = RunInputs.TYPE_CHOICE,
                    choices = listOf("up"),
                    required = false,
                ),
                ParameterSpec(
                    name = "marked",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    activeIf = ParameterCondition.Comparison(
                        left = ParameterOperand.Literal("yes"),
                        operator = ParameterOperator.EQUALS,
                        right = ParameterOperand.Field("lever"),
                    ),
                ),
            ),
            delivered = mapOf("marked" to SECRET),
            name = "marked",
            value = SECRET,
        ),
        // A parameter whose condition does not hold, with a value delivered for it.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "switch",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    defaultValue = ParameterDefault.Text("off"),
                ),
                ParameterSpec(
                    name = "asleep",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    activeIf = equals("switch", "on"),
                ),
            ),
            delivered = mapOf("switch" to "off", "asleep" to SECRET),
            name = "asleep",
            value = SECRET,
        ),
        // Another parameter whose condition does not hold, with a value delivered for it.
        NamedRefusal(
            declaration = listOf(
                ParameterSpec(
                    name = "curtain",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    defaultValue = ParameterDefault.Text("closed"),
                ),
                ParameterSpec(
                    name = "offstage",
                    type = RunInputs.TYPE_STRING,
                    required = false,
                    activeIf = equals("curtain", "open"),
                ),
            ),
            delivered = mapOf("curtain" to "closed", "offstage" to SECRET),
            name = "offstage",
            value = SECRET,
        ),
    )

    /**
     * A refusal that names a parameter, and the name it has to carry.
     *
     * The [declaration] and the [delivered] values are what the authority refuses, the
     * [name] is the name the sentence has to carry, and the [value] is the text the caller
     * delivered and the sentence must not echo.
     */
    private data class NamedRefusal(
        val declaration: List<ParameterSpec>,
        val delivered: Map<String, String>,
        val name: String,
        val value: String,
    )

    /**
     * The declaration of a parameter of the type [type] that the run MAY leave out.
     */
    private fun optional(name: String, type: String = RunInputs.TYPE_STRING): ParameterSpec =
        ParameterSpec(name = name, type = type, required = false)

    /**
     * The declaration of a parameter of the type [type] that the run HAS to deliver.
     */
    private fun mandatory(name: String, type: String = RunInputs.TYPE_STRING): ParameterSpec =
        ParameterSpec(name = name, type = type, required = true)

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
     * The refusal the authority that resolves the options gives.
     *
     * The authority is asked the SAME question the route asked it, with the same values, so
     * the word of the rule and the detail the sentence has to carry are read from the
     * decision that refused and never written by hand.
     *
     * Which rule broke is a property of the FIXTURE —a provider nobody registered— and the
     * row is the one that builds it: the authority is asked to decide that case, and the
     * words come from its decision.
     */
    private fun optionsRefusal(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
        registry: OptionProviderRegistry,
    ): Authority {
        val effective = OptionParameters.effectiveValues(declaration, delivered)
        val resolution = OptionResolver.resolveAll(declaration, effective, registry)
        val refusal = assertInstanceOf(OptionResolution.Refused::class.java, resolution).refusal
        assertInstanceOf(
            OptionRefusal.TheProviderIsNotAuthorized::class.java,
            refusal,
            "the authority decided another rule than the one this fixture breaks",
        )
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
     * The FORM of the sentence of a refusal: the parts that differ from route to route
     * replaced by their MARKERS.
     *
     * The name of the parameter, the word of the rule and the detail are what each route fills
     * in; what the routes have to share is the sentence around them —the subject with the name
     * masked, the verb, and the word of the rule and the detail in their slots.
     *
     * The subject keeps its WORDS: a route that names a parameter and a route that names none
     * have to be told apart by their subjects, and a route that changed the subject it names
     * has to be told so by the others. Masking the whole subject would hide both, and a route
     * that began refusing the snapshot in the place of the parameter would answer with the
     * same marker and pass.
     */
    private fun formOf(message: String): String {
        val sentence = partsOf(message)
        val masked = message
            .replace(sentence.groupValues[4], "<detail>")
            .replace(sentence.groupValues[3], "<rule>")
        val name = NAME_IN_A_SUBJECT.find(sentence.groupValues[1])?.value
        return if (name == null) masked else masked.replace(name, "<name>")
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
         * The NAME a subject carries, with its quotes.
         *
         * The name is what differs from route to route —the declaration refuses 'undeclared',
         * the export refuses 'PATH', the options refuse 'branch'— and the words of the subject
         * that carry it are what the routes have to share.
         */
        private val NAME_IN_A_SUBJECT: Regex = Regex("'[^']+'")

        /**
         * The FORM of the sentence of a refusal.
         *
         * The subject is what the refusal is ABOUT —the parameter it names, or the parameters
         * of the run when it names none— and the word is the rule the authority declared and
         * the detail is the sentence that says which rule it was. The form is what the routes
         * share; the subject and the words are what each route fills in.
         */
        private val SENTENCE: Regex = Regex(
            "^the (parameter '[^']+'|parameters of the run|snapshot of the parameters) " +
                "(is|are) refused: ([a-z0-9-]+) \\((.+)\\)$",
        )
    }
}
