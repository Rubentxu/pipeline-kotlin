package dev.rubentxu.pipeline.v2.domain.option

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The options of a parameter, resolved: which provider may answer, what it is asked and
 * what its answer has to obey.
 *
 * ## The guarantee under trial
 *
 * That a provider is asked ONLY when its id is authorized, that it is asked with the values
 * of the dependencies and the type of each, and that an answer that breaks a limit is
 * REFUSED and never trimmed.
 *
 * ## Why the trimmed answer is the defect under trial
 *
 * Because a caller that received a part of an answer would not know that it received a
 * part: it would offer a set the provider never offered, and the run would be admitted
 * against texts nobody published.
 */
class OptionResolverTest {

    /**
     * A provider that answers with a fixed answer and counts the questions it received.
     */
    private class RecordingProvider(
        override val providerId: String,
        private val answer: OptionAnswer,
    ) : OptionProvider {
        var questions = 0
        var lastDependencies: List<OptionDependencyValue> = emptyList()

        override fun options(
            parameter: String,
            dependencies: List<OptionDependencyValue>,
        ): OptionAnswer {
            questions += 1
            lastDependencies = dependencies
            return answer
        }
    }

    private fun declaration(source: ParameterOptionSource) = listOf(
        ParameterSpec(name = "repo", type = "string"),
        ParameterSpec(name = "branch", type = "dynamic", options = source),
    )

    private fun source(providerId: String = "git-repository") = ParameterOptionSource(
        providerId = providerId,
        dependencies = listOf(OptionDependency("repo", "string")),
    )

    @Test
    fun `a provider that is not authorized is not asked`() {
        val provider = RecordingProvider("other-provider", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-option-provider-is-not-authorized", refused.refusal.reason)
        assertEquals(0, provider.questions, "the provider was asked and it is not authorized")
    }

    @Test
    fun `the provider is asked with the typed values of the dependencies`() {
        val provider = RecordingProvider("git-repository", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val available = assertInstanceOf(OptionResolution.Available::class.java, resolution)
        assertEquals(
            listOf(OptionDependencyValue("repo", "string", "acme/app")),
            provider.lastDependencies,
            "the provider is asked with the value and the type of the dependency",
        )
        assertEquals(listOf("main"), available.options.of("branch")?.values)
    }

    @Test
    fun `an answer that carries more texts than the limit allows is refused and not trimmed`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Offered(List(OptionResolver.MAX_OPTIONS + 1) { "branch-$it" }),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-options-are-not-bounded", refused.refusal.reason)
    }

    @Test
    fun `an answer with a text longer than the limit allows is refused`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Offered(listOf("b".repeat(OptionResolver.MAX_VALUE_LENGTH + 1))),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-options-are-not-bounded", refused.refusal.reason)
    }

    @Test
    fun `a run that carries no value for a dependency is refused before the provider is asked`() {
        val provider = RecordingProvider("git-repository", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            emptyMap(),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-option-dependency-is-missing", refused.refusal.reason)
        assertEquals(0, provider.questions, "the provider was asked without the value it needs")
    }

    @Test
    fun `a refusal of the provider is the refusal the caller reads`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Refused(
                OptionRefusal.TheProviderRefused("branch", "git-repository", "the host is down"),
            ),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-option-provider-refused", refused.refusal.reason)
    }

    @Test
    fun `two providers that claim the same id cannot be registered`() {
        val first = RecordingProvider("git-repository", OptionAnswer.Offered(emptyList()))
        val second = RecordingProvider("git-repository", OptionAnswer.Offered(emptyList()))

        val failure = runCatching { OptionProviderRegistry.of(first, second) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException, "the two providers were registered")
    }
}
