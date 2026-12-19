package dev.rubentxu.pipeline.v2.domain.option

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The number of texts the published contract lets a provider answer with.
 *
 * It is written HERE and not read from [OptionResolver]: the number IS the published
 * contract, and a test that reads it from the code it judges cannot see it move.
 */
private const val PUBLISHED_TEXTS = 32

/** One text more than the published contract allows. */
private const val PUBLISHED_TEXTS_OVER = 33

/**
 * The number of characters one text of the published contract may have.
 *
 * It is written HERE and not read from [OptionResolver], for the same reason the number of
 * texts is.
 */
private const val PUBLISHED_CHARACTERS = 512

/** One character more than the published contract allows. */
private const val PUBLISHED_CHARACTERS_OVER = 513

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
 * ## Why the limits are written HERE and not read from the code
 *
 * Because a limit the test reads from the code it judges is a limit the test cannot see
 * move: `MAX_OPTIONS + 1` is true for EVERY value of `MAX_OPTIONS`, so a limit that
 * grew by one left every row green. The published numbers are written here, and the rows
 * that use them say what the answer of a run looks like on each side of the limit.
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
            mapOf("repo" to "acme/app", "branch" to "main"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-option-provider-is-not-authorized", refused.refusal.reason)
        assertEquals(0, provider.questions, "the provider was asked and it is not authorized")
    }

    @Test
    fun `a provider nobody registered is refused before the dependencies are read`() {
        val provider = RecordingProvider("other-provider", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("branch" to "main"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals(
            "the-option-provider-is-not-authorized",
            refused.refusal.reason,
            "the dependency was read before the provider was looked up",
        )
        assertEquals(0, provider.questions, "the provider was asked and it is not authorized")
    }

    @Test
    fun `a provider nobody registered is refused even when the run carries no value for it`() {
        val provider = RecordingProvider("other-provider", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals(
            "the-option-provider-is-not-authorized",
            refused.refusal.reason,
            "the authorization depends on the values the run carries",
        )
        assertEquals(0, provider.questions, "the provider was asked and it is not authorized")
    }

    @Test
    fun `the provider is asked with the typed values of the dependencies`() {
        val provider = RecordingProvider("git-repository", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app", "branch" to "main"),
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
    fun `the published limit of texts is 32`() {
        assertEquals(
            PUBLISHED_TEXTS,
            OptionResolver.MAX_OPTIONS,
            "the published limit of texts is not the one this build offers",
        )
    }

    @Test
    fun `an answer of exactly 32 texts is accepted`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Offered(List(PUBLISHED_TEXTS) { "branch-$it" }),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app", "branch" to "main"),
            registry,
        )

        val available = assertInstanceOf(OptionResolution.Available::class.java, resolution)
        val texts = available.options.of("branch")?.values.orEmpty()
        assertEquals(PUBLISHED_TEXTS, texts.size, "the answer of 32 texts was not carried whole")
    }

    @Test
    fun `an answer of 33 texts is refused and not trimmed`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Offered(List(PUBLISHED_TEXTS_OVER) { "branch-$it" }),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app", "branch" to "main"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-options-are-not-bounded", refused.refusal.reason)
    }

    @Test
    fun `the published limit of characters is 512`() {
        assertEquals(
            PUBLISHED_CHARACTERS,
            OptionResolver.MAX_VALUE_LENGTH,
            "the published limit of characters is not the one this build offers",
        )
    }

    @Test
    fun `a text of exactly 512 characters is accepted`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Offered(listOf("b".repeat(PUBLISHED_CHARACTERS))),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app", "branch" to "main"),
            registry,
        )

        val available = assertInstanceOf(OptionResolution.Available::class.java, resolution)
        val texts = available.options.of("branch")?.values.orEmpty()
        assertEquals(1, texts.size, "the answer of one text was not carried whole")
        assertEquals(PUBLISHED_CHARACTERS, texts.first().length, "the text was not carried whole")
    }

    @Test
    fun `a text of 513 characters is refused`() {
        val provider = RecordingProvider(
            "git-repository",
            OptionAnswer.Offered(listOf("b".repeat(PUBLISHED_CHARACTERS_OVER))),
        )
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app", "branch" to "main"),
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
            mapOf("branch" to "main"),
            registry,
        )

        val refused = assertInstanceOf(OptionResolution.Refused::class.java, resolution)
        assertEquals("the-option-dependency-is-missing", refused.refusal.reason)
        assertEquals(0, provider.questions, "the provider was asked without the value it needs")
    }

    @Test
    fun `a parameter the run carries no value for is not resolved`() {
        val provider = RecordingProvider("git-repository", OptionAnswer.Offered(listOf("main")))
        val registry = OptionProviderRegistry.of(provider)

        val resolution = OptionResolver.resolveAll(
            declaration(source()),
            mapOf("repo" to "acme/app"),
            registry,
        )

        val available = assertInstanceOf(OptionResolution.Available::class.java, resolution)
        assertNull(
            available.options.of("branch"),
            "a parameter the run carries no value for was resolved",
        )
        assertEquals(
            0,
            provider.questions,
            "the provider was asked about a parameter this run does not carry",
        )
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
            mapOf("repo" to "acme/app", "branch" to "main"),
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
