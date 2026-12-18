package dev.rubentxu.pipeline.v2.dsl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The value of a parameter, read while the plan is built.
 *
 * ## The guarantee under trial
 *
 * That the read answers the value the RUN was given — or the default the declaration carries
 * when the run gave nothing — as the case the declared type names, and that absence and the
 * empty text stay two different answers. The map the run delivered is the only input: no row
 * here sets an environment variable or a property, because the values do not travel through
 * the process.
 *
 * ## Why the rows read through the DSL
 *
 * Because the read is what the DSL offers an author, and the rules that resolve the value live
 * beside the admission of the run. A row that tested a helper of its own would pin the helper
 * and not the read the script performs.
 */
class ParameterValueReadingTest {

    @Test
    fun `the pipeline scope reads the delivered value as the case its type names`() {
        var deploy: ParameterValue? = null
        var target: ParameterValue? = null
        var mode: ParameterValue? = null

        PipelineInputs.of(
            mapOf("deploy" to "true", "target" to "prod", "mode" to "safe"),
        ).pipeline {
            parameters {
                boolean("deploy", defaultValue = false)
                string("target", defaultValue = "staging")
                choice("mode", values = listOf("fast", "safe"), defaultValue = "fast")
            }
            deploy = paramValue("deploy")
            target = paramValue("target")
            mode = paramValue("mode")
        }

        assertEquals(ParameterValue.Flag(true), deploy)
        assertEquals(ParameterValue.Text("prod"), target)
        assertEquals(ParameterValue.Choice("safe"), mode)
    }

    @Test
    fun `a parameter that was not delivered answers the default its declaration carries`() {
        var target: ParameterValue? = null
        var deploy: ParameterValue? = null

        PipelineInputs.EMPTY.pipeline {
            parameters {
                string("target", defaultValue = "staging")
                boolean("deploy", defaultValue = true)
            }
            target = paramValue("target")
            deploy = paramValue("deploy")
        }

        assertEquals(ParameterValue.Text("staging"), target)
        assertEquals(ParameterValue.Flag(true), deploy)
    }

    @Test
    fun `an absent parameter is not the empty text`() {
        var absent: ParameterValue? = null
        var empty: ParameterValue? = null

        PipelineInputs.of(mapOf("empty" to "")).pipeline {
            parameters {
                string("absent", required = false)
                string("empty", required = false)
            }
            absent = paramValue("absent")
            empty = paramValue("empty")
        }

        assertEquals(
            ParameterValue.Absent,
            absent,
            "nobody delivered it and its declaration carries no default",
        )
        assertEquals(
            ParameterValue.Text(""),
            empty,
            "the empty text was delivered, and it is a value",
        )
    }

    @Test
    fun `a stage body reads the value and the plan carries it`() {
        val spec = PipelineInputs.of(mapOf("target" to "prod")).pipeline {
            parameters { string("target", defaultValue = "staging") }
            stages {
                stage("eager") {
                    val target = when (val value = paramValue("target")) {
                        is ParameterValue.Text -> value.value
                        else -> "none"
                    }
                    echo("plan-read-" + target)
                }
            }
        }

        val step = assertInstanceOf(StepSpec.Echo::class.java, spec.stages.single().steps.single())
        assertEquals("plan-read-prod", step.text)
    }

    @Test
    fun `the stages scope declares the stage the value the run delivered asks for`() {
        val spec = PipelineInputs.of(mapOf("deploy" to "true")).pipeline {
            parameters { boolean("deploy", defaultValue = false) }
            stages {
                stage("base") { echo("base") }
                if (paramValue("deploy") == ParameterValue.Flag(true)) {
                    stage("deploy") { echo("deploy") }
                }
            }
        }

        assertEquals(
            listOf("base", "deploy"),
            spec.stages.map { it.name },
            "the delivered value asked for the stage and the declaration's default did not",
        )
    }

    @Test
    fun `a parameter the pipeline does not declare is refused by name`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            PipelineInputs.EMPTY.pipeline {
                parameters { string("target", defaultValue = "staging") }
                paramValue("missing")
            }
        }

        assertTrue(
            refusal.message.orEmpty().contains("missing"),
            "the refusal names the parameter: ${refusal.message}",
        )
    }

    @Test
    fun `a value that does not fit the declared type is refused by name without echoing the value`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            PipelineInputs.of(mapOf("dryRun" to "yes-please")).pipeline {
                parameters { boolean("dryRun") }
                paramValue("dryRun")
            }
        }

        val message = refusal.message.orEmpty()
        assertTrue(message.contains("dryRun"), "the refusal names the parameter: $message")
        assertTrue(message.contains("boolean"), "the refusal names the type: $message")
        assertFalse(message.contains("yes-please"), "the refusal does not echo the value: $message")
    }

    @Test
    fun `a choice outside the declared set is refused by name without echoing the value`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            PipelineInputs.of(mapOf("mode" to "turbo")).pipeline {
                parameters {
                    choice("mode", values = listOf("fast", "safe"), defaultValue = "fast")
                }
                paramValue("mode")
            }
        }

        val message = refusal.message.orEmpty()
        assertTrue(message.contains("mode"), "the refusal names the parameter: $message")
        assertTrue(message.contains("choice"), "the refusal names the type: $message")
        assertFalse(message.contains("turbo"), "the refusal does not echo the value: $message")
    }

    @Test
    fun `a parameter declared after the read is not declared while the read happens`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            PipelineInputs.EMPTY.pipeline {
                paramValue("target")
                parameters { string("target", defaultValue = "staging") }
            }
        }

        assertTrue(
            refusal.message.orEmpty().contains("target"),
            "the read saw the declaration collected so far: ${refusal.message}",
        )
    }
}
