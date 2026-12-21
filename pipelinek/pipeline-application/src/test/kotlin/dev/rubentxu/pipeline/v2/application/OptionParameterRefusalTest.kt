package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionAnswer
import dev.rubentxu.pipeline.v2.domain.option.OptionDependencyValue
import dev.rubentxu.pipeline.v2.domain.option.OptionProvider
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.domain.option.OptionResolution
import dev.rubentxu.pipeline.v2.domain.option.OptionResolver
import dev.rubentxu.pipeline.v2.dsl.OptionParameters
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * The refusal of the options of a parameter, said ONCE and without the value.
 *
 * ## The guarantee under trial
 *
 * That a refusal of the options names the parameter and the rule that broke, and that it
 * never publishes the value the caller delivered. An option that went stale IS a value the
 * caller delivered, and a refusal that echoed it would hand it to whoever reads the log.
 *
 * ## Why the word of the rule is READ and not written here
 *
 * Because the word belongs to the authority that declared it: a row that froze the spelling
 * of the rule would protect the spelling instead of the rule, and a rule that is renamed is
 * renamed in the guard the same day. Every row below asks the authority that decided its
 * refusal and compares the word that authority declared with the word that occupies the
 * slot the sentence declares for it.
 *
 * ## Why the word is asked for in its SLOT and not by presence
 *
 * Because the presence of a word in a text says nothing about the place the word occupies: a
 * sentence that carried the word of the rule anywhere else —in the detail, say— would
 * answer a question it was not asked. The sentence is read as the FORM it declares, and
 * the word is compared in the slot that form reserves for it.
 *
 * ## Why an empty word is refused
 *
 * Because an empty word is in every text: a row that compared with one would hold whatever
 * the refusal printed and would prove nothing about the rule that broke. The word the
 * authority declared is never empty, and the form of the sentence admits no empty word
 * either.
 */
class OptionParameterRefusalTest {

    /**
     * A provider that offers a fixed set of texts.
     */
    private class FixedProvider(
        override val providerId: String,
        private val texts: List<String>,
    ) : OptionProvider {

        /** How many times this provider was asked. */
        val questions = java.util.concurrent.atomic.AtomicInteger(0)

        override fun options(
            parameter: String,
            dependencies: List<OptionDependencyValue>,
        ): OptionAnswer {
            questions.incrementAndGet()
            return OptionAnswer.Offered(texts)
        }
    }

    /** The declaration whose `branch` depends on `repo` and on the boolean `flag`. */
    private val declarationWithDependency: List<ParameterSpec> = listOf(
        ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
        ParameterSpec(name = "flag", type = RunInputs.TYPE_BOOLEAN),
        ParameterSpec(
            name = "branch",
            type = RunInputs.TYPE_DYNAMIC,
            options = ParameterOptionSource(
                providerId = "git-repository",
                dependencies = listOf(
                    OptionDependency("repo", RunInputs.TYPE_STRING),
                    OptionDependency("flag", RunInputs.TYPE_BOOLEAN),
                ),
            ),
        ),
    )

    @Test
    fun `the refusal of the options names the rule that broke`() {
        val authority = OptionRefusal.TheProviderIsNotAuthorized("branch", "git-repository")

        val refusal = capture { ParameterRefusal.againstOptions(authority) }

        assertRule(refusal, authorityOf(authority.reason, authority.detail), "branch")
    }

    @Test
    fun `a run whose option went stale is refused without the value it carried`() {
        val secret = "s3cr3t-branch"
        val declaration = listOf(
            ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                options = ParameterOptionSource(
                    providerId = "git-repository",
                    dependencies = listOf(OptionDependency("repo", RunInputs.TYPE_STRING)),
                ),
            ),
        )
        val provider = FixedProvider("git-repository", listOf("main", "develop"))
        val delivered = mapOf("repo" to "acme/app", "branch" to secret)
        val authority = staleAuthority(declaration, delivered, OptionProviderRegistry.of(provider))
        provider.questions.set(0)

        val refusal = capture {
            RunParameters.of(delivered, declaration, OptionProviderRegistry.of(provider))
        }

        assertRule(refusal, authority, "branch")
        assertFalse(refusal.stderr.contains(secret), "the refusal echoed the value")
        assertEquals(1, provider.questions.get(), "the stale option was not asked about once")
    }

    @Test
    fun `a provider nobody registered is refused before it is asked`() {
        val declaration = listOf(
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                options = ParameterOptionSource(providerId = "git-repository"),
            ),
        )
        val delivered = mapOf("branch" to "main")
        val authority = optionsAuthority(declaration, delivered, OptionProviderRegistry.EMPTY)

        val refusal = capture {
            RunParameters.of(delivered, declaration, OptionProviderRegistry.EMPTY)
        }

        assertRule(refusal, authority, "branch")
    }

    @Test
    fun `a dependency of the wrong type is refused locally and the provider is never asked`() {
        val provider = FixedProvider("git-repository", listOf("main", "develop"))
        val secret = "s3cr3t-yes"

        val refusal = capture {
            RunParameters.of(
                mapOf("repo" to "acme/app", "flag" to secret, "branch" to "main"),
                declarationWithDependency,
                OptionProviderRegistry.of(provider),
            )
        }

        val expected = RunInputsRefusal.TheValueHasTheWrongType("flag", RunInputs.TYPE_BOOLEAN)
        assertTrue(
            refusal.exit.message.contains("${expected.reason} (${expected.detail})"),
            "the refusal did not name the local rule: '${refusal.exit.message}'",
        )
        assertFalse(refusal.stderr.contains(secret), "the refusal echoed the delivered value")
        assertEquals(
            0,
            provider.questions.get(),
            "a provider question was spent on a local refusal",
        )
    }

    @Test
    fun `a sound dynamic value is asked about exactly once`() {
        val provider = FixedProvider("git-repository", listOf("main", "develop"))
        val inputs = RunParameters.of(
            mapOf("repo" to "acme/app", "flag" to "true", "branch" to "main"),
            declarationWithDependency,
            OptionProviderRegistry.of(provider),
        )

        assertEquals("main", inputs.values["branch"], "the offered option was not kept")
        assertEquals(
            1,
            provider.questions.get(),
            "a sound value was not asked about exactly once",
        )
    }

    @Test
    fun `a provider nobody registered does not refuse a run that carries no value for it`() {
        val declaration = listOf(
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                required = false,
                options = ParameterOptionSource(providerId = "git-repository"),
            ),
        )

        val inputs = RunParameters.of(emptyMap(), declaration, OptionProviderRegistry.EMPTY)

        assertFalse(
            inputs.values.containsKey("branch"),
            "a parameter the run does not carry gained a value: ${inputs.values}",
        )
    }

    /**
     * The WORD and the DETAIL that the authority that decided a refusal declared.
     *
     * The word is never empty. An empty word is in every text, so a row that compared with
     * one would hold whatever the refusal printed and would prove nothing about the rule
     * that broke.
     */
    private fun authorityOf(reason: String, detail: String): Authority {
        assertTrue(
            reason.isNotEmpty(),
            "the authority declared no word: the row would hold whatever the refusal printed",
        )
        return Authority(reason, detail)
    }

    /**
     * The refusal the authority that resolves the OPTIONS gave.
     *
     * The authority is asked the SAME question the route asked it, with the same values, so
     * the word of the rule and the detail the sentence has to carry are read from the
     * decision that refused and never written by hand.
     *
     * Which rule broke is a property of the FIXTURE —a provider nobody registered— and the
     * row is the one that builds it: the authority is asked to decide that case, and the
     * words come from its decision.
     */
    private fun optionsAuthority(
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
        return authorityOf(refusal.reason, refusal.detail)
    }

    /**
     * The refusal the authority that judges the VALUES against the DECLARATION gave.
     *
     * The options in effect are resolved first, because the rule that broke is about the
     * value the caller delivered and not about the options: the judge is asked about the
     * same values the route asked about, with the same options in effect, and the words
     * come from its decision.
     */
    private fun staleAuthority(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
        registry: OptionProviderRegistry,
    ): Authority {
        val effective = OptionParameters.effectiveValues(declaration, delivered)
        val resolution = OptionResolver.resolveAll(declaration, effective, registry)
        val options = assertInstanceOf(OptionResolution.Available::class.java, resolution).options
        val outcome = RunInputs.of(declaration, delivered, options)
        val refusal = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
        assertInstanceOf(
            RunInputsRefusal.TheOptionIsStale::class.java,
            refusal,
            "the authority decided another rule than the one this fixture breaks",
        )
        return authorityOf(refusal.reason, refusal.detail)
    }

    /**
     * The sentence says what the authority that decided the refusal declared.
     *
     * The sentence is read as the FORM it declares, and every fact is compared in the slot
     * that form reserves for it: the subject, the word of the rule and the detail. The word
     * of the rule is the one the authority declared, so a sentence that carried the word
     * anywhere else does not answer for it.
     */
    private fun assertRule(refusal: Refusal, authority: Authority, parameter: String) {
        assertTrue(
            refusal.stderr.contains(refusal.exit.message),
            "the operator read no sentence: '${refusal.stderr}'",
        )
        val sentence = partsOf(refusal.exit.message)
        assertEquals(
            "parameter '$parameter'",
            sentence.groupValues[1],
            "the sentence is not about the parameter it refuses: '${refusal.exit.message}'",
        )
        assertEquals(
            authority.reason,
            sentence.groupValues[3],
            "the sentence does not carry the word of the rule the authority declared: '${refusal.exit.message}'",
        )
        assertEquals(
            authority.detail,
            sentence.groupValues[4],
            "the sentence does not carry the detail the authority declared: '${refusal.exit.message}'",
        )
    }

    /**
     * The WORD and the DETAIL an authority declared, read on every row.
     *
     * The two facts travel together because the sentence carries them together: the word
     * says which rule broke and the detail says which case of it was.
     */
    private data class Authority(val reason: String, val detail: String)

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
     * The refusal the call raised, and what the operator read while it was raised.
     */
    private data class Refusal(val exit: CliExit, val stderr: String)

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

    private companion object {

        /**
         * The FORM of the sentence of a refusal.
         *
         * The subject is what the refusal is ABOUT —the parameter it names— and the word is
         * the rule the authority declared and the detail is the sentence that says which
         * rule it was. The slot of the word admits no empty word: a sentence with an empty
         * word is not the sentence of a refusal.
         */
        private val SENTENCE: Regex = Regex(
            "^the (parameter '[^']+'|parameters of the run|snapshot of the parameters) " +
                "(is|are) refused: ([a-z0-9-]+) \\((.+)\\)$",
        )
    }
}
