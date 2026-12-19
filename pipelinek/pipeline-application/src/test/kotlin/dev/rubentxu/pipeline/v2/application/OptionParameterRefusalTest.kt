package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionAnswer
import dev.rubentxu.pipeline.v2.domain.option.OptionDependencyValue
import dev.rubentxu.pipeline.v2.domain.option.OptionProvider
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import org.junit.jupiter.api.Assertions.assertFalse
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
 */
class OptionParameterRefusalTest {

    /**
     * A provider that offers a fixed set of texts.
     */
    private class FixedProvider(
        override val providerId: String,
        private val texts: List<String>,
    ) : OptionProvider {
        override fun options(
            parameter: String,
            dependencies: List<OptionDependencyValue>,
        ): OptionAnswer = OptionAnswer.Offered(texts)
    }

    @Test
    fun `the refusal of the options names the rule that broke`() {
        val refusal = capture {
            ParameterRefusal.againstOptions(
                OptionRefusal.TheProviderIsNotAuthorized("branch", "git-repository"),
            )
        }

        assertTrue(
            refusal.stderr.contains("the-option-provider-is-not-authorized"),
            "the refusal did not name the rule",
        )
        assertTrue(refusal.stderr.contains("branch"), "the refusal did not name the parameter")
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
        val registry = OptionProviderRegistry.of(
            FixedProvider("git-repository", listOf("main", "develop")),
        )

        val refusal = capture {
            RunParameters.of(
                mapOf("repo" to "acme/app", "branch" to secret),
                declaration,
                registry,
            )
        }

        assertTrue(
            refusal.stderr.contains("the-option-is-stale"),
            "the refusal did not name the rule",
        )
        assertFalse(refusal.stderr.contains(secret), "the refusal echoed the value")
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

        val refusal = capture {
            RunParameters.of(mapOf("branch" to "main"), declaration, OptionProviderRegistry.EMPTY)
        }

        assertTrue(
            refusal.stderr.contains("the-option-provider-is-not-authorized"),
            "the refusal did not name the rule",
        )
    }

    @Test
    fun `a provider nobody registered is refused even when the run carries no value for it`() {
        val declaration = listOf(
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                required = false,
                options = ParameterOptionSource(providerId = "git-repository"),
            ),
        )

        val refusal = capture {
            RunParameters.of(emptyMap(), declaration, OptionProviderRegistry.EMPTY)
        }

        assertTrue(
            refusal.stderr.contains("the-option-provider-is-not-authorized"),
            "the refusal did not name the rule",
        )
    }

    /**
     * The refusal the call raised, and what the operator read while it was raised.
     */
    private data class Refusal(val stderr: String)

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
            return Refusal(bytes.toString(Charsets.UTF_8))
        } finally {
            System.setErr(original)
        }
        throw AssertionError("the call did not refuse the run")
    }
}
