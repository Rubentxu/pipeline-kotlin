package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.MapRuntimeConfig
import dev.rubentxu.pipeline.v2.domain.post.PostCondition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The assembly of stages from their declarations and context, read back as cases.
 *
 * ## The guarantee under trial
 *
 * The stages enter the plan in the order they were written, each one in a
 * fresh scope: the options, the variables and the steps one stage declares
 * stay with that stage, so a timeout declared by one stage is never the
 * timeout of the next. The variables of the pipeline are the default of
 * every stage, name by name, and a stage that declares a name keeps its own
 * value for it. Declaring no variables and declaring an empty set stay two
 * different statements, and so do declaring no options and declaring
 * options with no deadline. A stage that produces a carrier nobody consumes
 * is refused while it is still being built.
 *
 * ## Why the instrument is this cheap
 *
 * An assembly is plain data in and plain data out, so the rows assemble real
 * builders — the ones a `pipeline { }` block collects — and read the plan
 * back, and the consumer rows write the same declarations through
 * `pipeline { }` and compare. No infrastructure stands between the two, so
 * a row that goes red names the assembly rule that broke and nothing else.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class StageAssemblyTest {

    /** A builder for the stage [name] carrying [steps] and no options or variables of its own. */
    private fun builder(name: String, steps: List<StepSpec> = emptyList()) =
        StageBuilder(name, steps)

    @Test
    fun `the stages keep the order they were written in`() {
        val post = PostConditionSpec(
            linkedMapOf(PostCondition.ALWAYS to listOf(StepSpec.Echo("always"))),
        )
        val specs = StageAssembly.specs(
            listOf(
                builder("build", listOf(StepSpec.Echo("one"))),
                StageBuilder("test", listOf(StepSpec.Shell("make test")), post = post),
                builder("deploy"),
            ),
            null,
        )

        assertEquals(listOf("build", "test", "deploy"), specs.map { it.name })
        assertEquals(listOf(StepSpec.Echo("one")), specs[0].steps)
        assertEquals(listOf(StepSpec.Shell("make test")), specs[1].steps)
        assertEquals(emptyList<StepSpec>(), specs[2].steps)
        assertEquals(post, specs[1].post)
    }

    @Test
    fun `each stage keeps its own timeout and absent options stay absent`() {
        val specs = StageAssembly.specs(
            listOf(
                StageBuilder("first", emptyList(), OptionsSpec(60)),
                builder("second"),
                StageBuilder("third", emptyList(), OptionsSpec()),
                StageBuilder("fourth", emptyList(), OptionsSpec(5)),
            ),
            null,
        )

        assertEquals(listOf("first", "second", "third", "fourth"), specs.map { it.name })
        assertEquals(
            listOf(OptionsSpec(60), null, OptionsSpec(), OptionsSpec(5)),
            specs.map { it.options },
        )
        assertEquals(listOf(60L, null, null, 5L), specs.map { it.options?.timeout })
    }

    @Test
    fun `two stages declared in sequence keep order and timeout scope`() {
        val config = MapRuntimeConfig.empty()
        val first = StageAssembly.declare(config, null, ParameterReader.EMPTY, "first") {
            options { timeout(60) }
            echo("first")
        }
        val second = StageAssembly.declare(config, null, ParameterReader.EMPTY, "second") {
            options { timeout = 30 }
            echo("second")
        }
        val third = StageAssembly.declare(config, null, ParameterReader.EMPTY, "third") {
            echo("third")
        }

        val specs = StageAssembly.specs(listOf(first, second, third), null)

        assertEquals(listOf("first", "second", "third"), specs.map { it.name })
        assertEquals(listOf(60L, 30L, null), specs.map { it.options?.timeout })
        assertEquals(listOf(StepSpec.Echo("first")), specs[0].steps)
        assertEquals(listOf(StepSpec.Echo("second")), specs[1].steps)
        assertEquals(listOf(StepSpec.Echo("third")), specs[2].steps)
    }

    @Test
    fun `the variables of the pipeline are the default of a stage name by name`() {
        val specs = StageAssembly.specs(
            listOf(
                StageBuilder("own", emptyList(), environment = mapOf("TARGET" to "from-the-stage")),
                builder("none"),
                StageBuilder("empty", emptyList(), environment = emptyMap()),
            ),
            EnvironmentSpec(mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry")),
        )

        assertEquals(
            mapOf("TARGET" to "from-the-stage", "REGISTRY" to "registry"),
            specs[0].environment,
        )
        assertEquals(
            mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry"),
            specs[1].environment,
        )
        assertEquals(
            mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry"),
            specs[2].environment,
        )
    }

    @Test
    fun `absent variables and an empty declaration stay apart`() {
        val absent = StageAssembly.specs(listOf(builder("build")), null)
        val empty = StageAssembly.specs(listOf(builder("build")), EnvironmentSpec(emptyMap()))
        val declaredEmpty = StageAssembly.specs(
            listOf(StageBuilder("build", emptyList(), environment = emptyMap())),
            null,
        )

        assertNull(absent.single().environment)
        assertNotNull(empty.single().environment)
        assertEquals(emptyMap<String, String>(), empty.single().environment)
        assertNotNull(declaredEmpty.single().environment)
        assertEquals(emptyMap<String, String>(), declaredEmpty.single().environment)
    }

    @Test
    fun `a read inside a declared stage sees the variables the pipeline handed it`() {
        var read: String? = null
        StageAssembly.declare(
            MapRuntimeConfig.empty(),
            EnvironmentSpec(mapOf("TARGET" to "from-the-pipeline")),
            ParameterReader.EMPTY,
            "build",
        ) {
            read = env("TARGET")
        }

        assertEquals("from-the-pipeline", read)
    }

    @Test
    fun `a carrier discarded inside a declared stage is refused`() {
        assertThrows(IllegalStateException::class.java) {
            StageAssembly.declare(MapRuntimeConfig.empty(), null, ParameterReader.EMPTY, "build") {
                retry(1) {
                    scmGit("https://example.test/descartado.git")
                }
            }
        }
    }

    @Test
    fun `stages assembled directly and stages written by an author are the same stages`() {
        val direct = StageAssembly.specs(
            listOf(
                StageBuilder(
                    "build",
                    listOf(StepSpec.Echo("one")),
                    OptionsSpec(60),
                    mapOf("TARGET" to "from-the-stage"),
                ),
                builder("test", listOf(StepSpec.Shell("make test"))),
                StageBuilder("deploy", emptyList(), OptionsSpec(), emptyMap()),
            ),
            EnvironmentSpec(mapOf("TARGET" to "from-the-pipeline", "REGISTRY" to "registry")),
        )
        val written = pipeline {
            environment {
                env("TARGET", "from-the-pipeline")
                env("REGISTRY", "registry")
            }
            stages {
                stage("build") {
                    environment { env("TARGET", "from-the-stage") }
                    options { timeout(60) }
                    echo("one")
                }
                stage("test") {
                    sh("make test")
                }
                stage("deploy") {
                    environment { }
                    options { }
                }
            }
        }.stages

        assertEquals(direct, written)
        assertEquals(listOf("build", "test", "deploy"), written.map { it.name })
        assertEquals(listOf(60L, null, null), written.map { it.options?.timeout })
    }
}
