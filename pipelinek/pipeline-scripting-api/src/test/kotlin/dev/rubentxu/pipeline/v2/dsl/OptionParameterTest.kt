package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionDependencyValue
import dev.rubentxu.pipeline.v2.domain.option.ResolvedOptions
import dev.rubentxu.pipeline.v2.domain.option.ResolvedParameterOptions
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A parameter whose texts come from a provider: how it is declared, how it is described and
 * how the run that carries a stale option is refused.
 *
 * ## The guarantee under trial
 *
 * That the declaration names the provider and never the texts it offers, that the texts are
 * the ones in effect at the moment the run is admitted, and that a value which is not among
 * them is refused by name.
 *
 * ## Why the DESCRIPTOR is under trial here
 *
 * Because the descriptor is what a consumer reads to know what a pipeline asks for, and a
 * descriptor that carried the texts a provider offered would be a document with one answer
 * frozen in it: the answer of the moment the document was written, presented as the
 * contract of the pipeline.
 */
class OptionParameterTest {

    private val source = ParameterOptionSource(
        providerId = "git-repository",
        dependencies = listOf(OptionDependency("repo", "string")),
    )

    private val declaration = listOf(
        ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
        ParameterSpec(name = "branch", type = RunInputs.TYPE_DYNAMIC, options = source),
    )

    @Test
    fun `a dynamic parameter without a provider is refused`() {
        val refused = RunInputs.declarationRefusal(
            listOf(ParameterSpec(name = "branch", type = RunInputs.TYPE_DYNAMIC)),
        )

        assertTrue(refused != null, "a dynamic parameter without a provider was accepted")
        assertEquals("the-declaration-is-not-legal", refused?.reason)
    }

    @Test
    fun `a parameter that declares a provider and is not dynamic is refused`() {
        val refused = RunInputs.declarationRefusal(
            listOf(
                ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
                ParameterSpec(name = "branch", type = RunInputs.TYPE_STRING, options = source),
            ),
        )

        assertTrue(refused != null, "a parameter with a provider and another type was accepted")
        assertEquals("the-declaration-is-not-legal", refused?.reason)
    }

    @Test
    fun `a dependency that names a parameter nobody declares is refused`() {
        val refused = RunInputs.declarationRefusal(
            listOf(
                ParameterSpec(
                    name = "branch",
                    type = RunInputs.TYPE_DYNAMIC,
                    options = ParameterOptionSource(
                        providerId = "git-repository",
                        dependencies = listOf(OptionDependency("repo", "string")),
                    ),
                ),
            ),
        )

        assertTrue(refused != null, "a dependency on an undeclared parameter was accepted")
        assertEquals("the-declaration-is-not-legal", refused?.reason)
    }

    @Test
    fun `a dependency that expects another type is refused`() {
        val refused = RunInputs.declarationRefusal(
            listOf(
                ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
                ParameterSpec(
                    name = "branch",
                    type = RunInputs.TYPE_DYNAMIC,
                    options = ParameterOptionSource(
                        providerId = "git-repository",
                        dependencies = listOf(OptionDependency("repo", "boolean")),
                    ),
                ),
            ),
        )

        assertTrue(refused != null, "a dependency of another type was accepted")
        assertEquals("the-declaration-is-not-legal", refused?.reason)
    }

    @Test
    fun `a value among the options in effect is accepted`() {
        val outcome = RunInputs.of(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "main"),
            optionsInEffect(values = listOf("main", "develop")),
        )

        assertInstanceOf(RunInputsOutcome.Accepted::class.java, outcome)
    }

    @Test
    fun `a value that is not among the options in effect is refused as a stale option`() {
        val outcome = RunInputs.of(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "gone"),
            optionsInEffect(values = listOf("main", "develop")),
        )

        val refused = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
        assertEquals("the-option-is-stale", refused.reason)
        assertFalse(refused.detail.contains("gone"), "the refusal echoed the value")
    }

    @Test
    fun `a dynamic parameter without options in effect is refused`() {
        val outcome = RunInputs.of(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "main"),
            ResolvedOptions.EMPTY,
        )

        val refused = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
        assertEquals("the-options-were-not-resolved", refused.reason)
    }

    @Test
    fun `the options of another provider do not answer the run`() {
        val outcome = RunInputs.of(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "main"),
            optionsInEffect(values = listOf("main"), providerId = "catalog-service"),
        )

        val refused = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
        assertEquals("the-options-were-not-resolved", refused.reason)
    }

    @Test
    fun `the options resolved for other values of a dependency do not answer the run`() {
        val outcome = RunInputs.of(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "main"),
            optionsInEffect(values = listOf("main"), repository = "acme/other"),
        )

        val refused = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome).refusal
        assertEquals("the-options-were-not-resolved", refused.reason)
    }

    @Test
    fun `the local rules let a dynamic value through without deciding its membership`() {
        val refusal = RunInputs.localRefusal(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "gone"),
        )

        assertEquals(
            null,
            refusal,
            "a locally sound dynamic value was refused before any provider could answer",
        )
    }

    @Test
    fun `the local rules name a wrong type without echoing the value`() {
        val secret = "yes-but-secret"
        val withFlag = declaration + ParameterSpec(name = "flag", type = RunInputs.TYPE_BOOLEAN)
        val refusal = RunInputs.localRefusal(
            withFlag,
            mapOf("repo" to "acme/app", "branch" to "main", "flag" to secret),
        )

        val wrongType = assertInstanceOf(
            RunInputsRefusal.TheValueHasTheWrongType::class.java,
            refusal,
        )
        assertEquals("flag", wrongType.parameter, "the refusal named another parameter")
        assertFalse(refusal?.detail?.contains(secret) ?: true, "the refusal echoed the value")
    }

    @Test
    fun `the local rules name an unknown name and a missing obligation`() {
        val unknown = RunInputs.localRefusal(
            declaration,
            mapOf("repo" to "acme/app", "branch" to "main", "undeclared" to "x"),
        )
        assertInstanceOf(RunInputsRefusal.TheParameterIsUnknown::class.java, unknown)

        val missing = RunInputs.localRefusal(declaration, mapOf("repo" to "acme/app"))
        assertInstanceOf(RunInputsRefusal.TheParameterIsMissing::class.java, missing)
    }

    @Test
    fun `the local rules refuse a declaration whose dependency expects another type`() {
        val refusal = RunInputs.localRefusal(
            listOf(
                ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
                ParameterSpec(
                    name = "branch",
                    type = RunInputs.TYPE_DYNAMIC,
                    options = ParameterOptionSource(
                        providerId = "git-repository",
                        dependencies = listOf(OptionDependency("repo", RunInputs.TYPE_BOOLEAN)),
                    ),
                ),
            ),
            mapOf("repo" to "acme/app", "branch" to "main"),
        )

        assertEquals(
            "the-declaration-is-not-legal",
            refusal?.reason,
            "an invalid dependency was not refused locally",
        )
    }

    @Test
    fun `the local rules name a constraint, a dependency type and an inactive value`() {
        val constrained = listOf(
            ParameterSpec(
                name = "repo",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(minLength = 3),
            ),
            ParameterSpec(name = "branch", type = RunInputs.TYPE_DYNAMIC, options = source),
        )
        val constraint = RunInputs.localRefusal(
            constrained,
            mapOf("repo" to "ab", "branch" to "main"),
        )
        assertInstanceOf(RunInputsRefusal.TheValueBreaksAConstraint::class.java, constraint)

        val withFlag = listOf(
            ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
            ParameterSpec(name = "flag", type = RunInputs.TYPE_BOOLEAN),
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                options = ParameterOptionSource(
                    providerId = "git-repository",
                    dependencies = listOf(OptionDependency("flag", RunInputs.TYPE_BOOLEAN)),
                ),
            ),
        )
        val dependency = RunInputs.localRefusal(
            withFlag,
            mapOf("repo" to "acme/app", "flag" to "yes", "branch" to "main"),
        )
        assertInstanceOf(RunInputsRefusal.TheValueHasTheWrongType::class.java, dependency)

        val inactive = listOf(
            ParameterSpec(name = "mode", type = RunInputs.TYPE_STRING, required = false),
            ParameterSpec(
                name = "branch",
                type = RunInputs.TYPE_DYNAMIC,
                required = false,
                options = ParameterOptionSource(providerId = "git-repository"),
                activeIf = ParameterCondition.Comparison(
                    ParameterOperand.Field("mode"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("advanced"),
                ),
            ),
        )
        val deliveredInactive = RunInputs.localRefusal(
            inactive,
            mapOf("mode" to "fast", "branch" to "main"),
        )
        assertInstanceOf(RunInputsRefusal.TheParameterIsInactive::class.java, deliveredInactive)
    }

    @Test
    fun `the descriptor declares the provider and not the texts it offers`() {
        val description = ParameterDescription.of(declaration)

        val branch = description["properties"]?.jsonObject?.get("branch")?.jsonObject
        assertTrue(branch != null, "the descriptor does not describe the parameter")
        val options = branch?.get("x-pipelinek-options")?.jsonObject
        assertEquals("git-repository", options?.get("provider")?.jsonPrimitive?.content)
        val dependencies = options?.get("dependencies")?.jsonArray
        assertEquals(1, dependencies?.size)
        assertEquals("repo", dependencies?.get(0)?.jsonObject?.get("parameter")?.jsonPrimitive?.content)
        assertEquals("string", dependencies?.get(0)?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertFalse(branch?.containsKey("enum") ?: false, "the descriptor carried the texts")
    }

    @Test
    fun `the descriptor of a provider nobody registered is produced all the same`() {
        val description = ParameterDescription.of(
            listOf(
                ParameterSpec(
                    name = "branch",
                    type = RunInputs.TYPE_DYNAMIC,
                    options = ParameterOptionSource(providerId = "nobody-registered-this"),
                ),
            ),
        )

        val branch = description["properties"]?.jsonObject?.get("branch")?.jsonObject
        assertEquals(
            "nobody-registered-this",
            branch?.get("x-pipelinek-options")?.jsonObject?.get("provider")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `the DSL declares the dependencies with the types the declaration gives them`() {
        val spec = pipeline {
            parameters {
                string("repo")
                boolean("secure")
                dynamic("branch", providerId = "git-repository") {
                    dependsOn("repo")
                    dependsOn("secure")
                }
            }
        }

        assertEquals(RunInputs.TYPE_DYNAMIC, spec.parameters[2].type)
        assertEquals(
            ParameterOptionSource(
                providerId = "git-repository",
                dependencies = listOf(
                    OptionDependency("repo", RunInputs.TYPE_STRING),
                    OptionDependency("secure", RunInputs.TYPE_BOOLEAN),
                ),
            ),
            spec.parameters[2].options,
        )
    }

    @Test
    fun `a dependency on a parameter nobody declares is refused while the script is built`() {
        val failure = runCatching {
            pipeline {
                parameters {
                    dynamic("branch", providerId = "git-repository") {
                        dependsOn("repo")
                    }
                }
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException, "the script was built with a dangling dependency")
    }

    /**
     * The options in effect for the parameter 'branch', resolved for the repository
     * [repository] and answered by the provider [providerId].
     */
    private fun optionsInEffect(
        values: List<String>,
        providerId: String = "git-repository",
        repository: String = "acme/app",
    ): ResolvedOptions = ResolvedOptions.of(
        listOf(
            ResolvedParameterOptions(
                parameter = "branch",
                providerId = providerId,
                dependencies = listOf(
                    OptionDependencyValue("repo", RunInputs.TYPE_STRING, repository),
                ),
                values = values,
            ),
        ),
    )
}
