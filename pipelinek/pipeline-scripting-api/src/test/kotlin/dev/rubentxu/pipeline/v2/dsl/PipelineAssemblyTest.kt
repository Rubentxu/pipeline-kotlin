package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FormDescriptor
import dev.rubentxu.pipeline.v2.domain.FormField
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.post.PostCondition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The assembly of a plan from the facts a declaration collected, read back as cases.
 *
 * ## The guarantee under trial
 *
 * The stages enter the plan in the order they were written and the `post`
 * conditions enter it as they were declared; the variables of the pipeline are
 * the default of every stage, name by name, and a stage that declares a name
 * keeps its own value for it. A pipeline that declares no variables carries
 * none, and that statement is a different one from declaring an empty set. The
 * presentation enters the plan only when it can be honoured against the
 * parameters the pipeline declares.
 *
 * ## Why the instrument is this cheap
 *
 * An assembly is plain data in and plain data out, so the rows assemble real
 * builders — the ones a `pipeline { }` block collects — and read the plan back,
 * and the consumer rows write the same declarations through `pipeline { }` and
 * compare. No infrastructure stands between the two, so a row that goes red
 * names the assembly rule that broke and nothing else.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PipelineAssemblyTest {

    /** A builder for the stage [name] carrying [steps] and no variables of its own. */
    private fun builder(name: String, steps: List<StepSpec> = emptyList()) =
        StageBuilder(name, steps)

    /** The declaration [block] writes, through the scope an author writes it with. */
    private fun declared(block: ParametersScope.() -> Unit): List<ParameterSpec> =
        pipeline { parameters(block) }.parameters

    @Test
    fun `the stages keep the order they were written in`() {
        val spec = PipelineAssembly.assemble(
            stageBuilders = listOf(
                builder("build", listOf(StepSpec.Echo("one"))),
                builder("test", listOf(StepSpec.Shell("make test"))),
                builder("deploy"),
            ),
            parameters = emptyList(),
            environment = null,
            post = PostConditionSpec(),
            form = null,
        )

        assertEquals(listOf("build", "test", "deploy"), spec.stages.map { it.name })
        assertEquals(listOf(StepSpec.Echo("one")), spec.stages[0].steps)
        assertEquals(listOf(StepSpec.Shell("make test")), spec.stages[1].steps)
        assertEquals(emptyList<StepSpec>(), spec.stages[2].steps)
    }

    @Test
    fun `the post enters the plan as it was declared`() {
        val post = PostConditionSpec(
            linkedMapOf(
                PostCondition.SUCCESS to listOf(StepSpec.Echo("success")),
                PostCondition.ALWAYS to listOf(StepSpec.Echo("always")),
                PostCondition.FAILURE to listOf(StepSpec.Echo("failure")),
            ),
        )

        val spec = PipelineAssembly.assemble(
            stageBuilders = listOf(builder("build")),
            parameters = emptyList(),
            environment = null,
            post = post,
            form = null,
        )

        assertEquals(post, spec.post)
        assertEquals(
            listOf(PostCondition.SUCCESS, PostCondition.ALWAYS, PostCondition.FAILURE),
            spec.post.conditions.keys.toList(),
        )
        assertEquals(listOf(StepSpec.Echo("always")), spec.post.conditions[PostCondition.ALWAYS])
    }

    @Test
    fun `the variables of the pipeline are the default of a stage name by name`() {
        val spec = PipelineAssembly.assemble(
            stageBuilders = listOf(
                StageBuilder("own", emptyList(), environment = mapOf("TARGET" to "from-the-stage")),
                builder("none"),
                StageBuilder("empty", emptyList(), environment = emptyMap()),
            ),
            parameters = emptyList(),
            environment = EnvironmentSpec(mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry")),
            post = PostConditionSpec(),
            form = null,
        )

        assertEquals(
            mapOf("TARGET" to "from-the-stage", "REGISTRY" to "registry"),
            spec.stages[0].environment,
        )
        assertEquals(
            mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry"),
            spec.stages[1].environment,
        )
        assertEquals(
            mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry"),
            spec.stages[2].environment,
        )
        assertEquals(
            mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry"),
            spec.environment,
        )
    }

    @Test
    fun `absent variables and an empty declaration stay apart`() {
        val absent = PipelineAssembly.assemble(
            stageBuilders = listOf(builder("build")),
            parameters = emptyList(),
            environment = null,
            post = PostConditionSpec(),
            form = null,
        )
        val empty = PipelineAssembly.assemble(
            stageBuilders = listOf(builder("build")),
            parameters = emptyList(),
            environment = EnvironmentSpec(emptyMap()),
            post = PostConditionSpec(),
            form = null,
        )

        assertNull(absent.environment)
        assertNull(absent.stages.single().environment)
        assertNotNull(empty.environment)
        assertEquals(emptyMap<String, String>(), empty.environment)
        assertNotNull(empty.stages.single().environment)
        assertEquals(emptyMap<String, String>(), empty.stages.single().environment)
    }

    @Test
    fun `the parameters keep the declaration order and enter the plan as a copy`() {
        val declaredSpecs = declared {
            string("target", defaultValue = "staging")
            boolean("dryRun", defaultValue = false)
        }
        val collected = declaredSpecs.toMutableList()

        val spec = PipelineAssembly.assemble(
            stageBuilders = emptyList(),
            parameters = collected,
            environment = null,
            post = PostConditionSpec(),
            form = null,
        )
        collected.removeAt(0)

        assertEquals(listOf("target", "dryRun"), spec.parameters.map { it.name })
        assertEquals(declaredSpecs, spec.parameters)
    }

    @Test
    fun `a form nobody declared stays absent and an empty form is carried`() {
        val parameters = declared { string("target") }

        val absent = PipelineAssembly.assemble(emptyList(), parameters, null, PostConditionSpec(), null)
        val empty = PipelineAssembly.assemble(
            emptyList(),
            parameters,
            null,
            PostConditionSpec(),
            FormDescriptor(),
        )

        assertNull(absent.form)
        assertNotNull(empty.form)
        assertEquals(FormDescriptor(), empty.form)
    }

    @Test
    fun `a form that can be honoured enters the plan as it was declared`() {
        val form = FormDescriptor(fields = listOf(FormField("target", label = "Target")))
        val spec = PipelineAssembly.assemble(
            emptyList(),
            declared { string("target") },
            null,
            PostConditionSpec(),
            form,
        )

        assertEquals(form, spec.form)
    }

    @Test
    fun `a form that cannot be honoured is refused at assembly`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            PipelineAssembly.assemble(
                emptyList(),
                declared { string("target") },
                null,
                PostConditionSpec(),
                FormDescriptor(fields = listOf(FormField("region"))),
            )
        }

        assertTrue(
            refusal.message.orEmpty().contains("the form cannot be honoured"),
            "the refusal names the assembly judgement: ${refusal.message}",
        )
        assertTrue(
            refusal.message.orEmpty().contains("the-form-names-a-parameter-nobody-declares"),
            "the refusal names the reason: ${refusal.message}",
        )
    }

    @Test
    fun `a pipeline written by an author assembles the same plan`() {
        val spec = pipeline {
            environment { env("TARGET", "from-the-pipeline") }
            parameters {
                string("target", defaultValue = "staging")
            }
            stages {
                stage("own") {
                    environment { env("TARGET", "from-the-stage") }
                    echo("own")
                }
                stage("none") {
                    echo("none")
                }
            }
            post {
                always { echo("always") }
                success { echo("success") }
            }
            form {
                field("target")
            }
        }

        assertEquals(listOf("own", "none"), spec.stages.map { it.name })
        assertEquals(mapOf("TARGET" to "from-the-stage"), spec.stages[0].environment)
        assertEquals(mapOf("TARGET" to "from-the-pipeline"), spec.stages[1].environment)
        assertEquals(mapOf("TARGET" to "from-the-pipeline"), spec.environment)
        assertEquals(listOf("target"), spec.parameters.map { it.name })
        assertEquals(
            listOf(PostCondition.ALWAYS, PostCondition.SUCCESS),
            spec.post.conditions.keys.toList(),
        )
        assertEquals(listOf(FormField("target")), spec.form?.fields)
    }

    @Test
    fun `variables written after the stages still reach the stages in the plan`() {
        val spec = pipeline {
            stages {
                stage("build") { echo("hello") }
            }
            environment { env("TARGET", "from-the-pipeline") }
        }

        assertEquals(listOf("build"), spec.stages.map { it.name })
        assertEquals(mapOf("TARGET" to "from-the-pipeline"), spec.stages.single().environment)
        assertEquals(mapOf("TARGET" to "from-the-pipeline"), spec.environment)
    }
}
