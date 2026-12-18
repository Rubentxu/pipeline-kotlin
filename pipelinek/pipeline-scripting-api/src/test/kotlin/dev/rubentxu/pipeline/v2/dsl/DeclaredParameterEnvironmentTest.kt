package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.MapRuntimeConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The `env(name)` view of a declared parameter, read while the plan is built.
 *
 * ## The guarantee under trial
 *
 * A parameter the pipeline declared is a view of the environment too: `env(name)` answers its
 * EFFECTIVE value — the delivered one or the declared default — when no scope of the script
 * declares that name, and a declared parameter wins over a variable of the process with the same
 * name. A scope's `environment { }` declaration still wins by scope and does NOT rewrite
 * `paramValue`, which keeps answering the typed parameter. Absence and the empty text stay two
 * answers: `null` and `""`.
 *
 * ## Why the rows read through the DSL
 *
 * Because the read is what an author writes, and the rules that resolve the value live beside the
 * admission of the run. The runtime lane observes the environment a real `sh` step receives; this
 * lane observes the read of the body.
 */
class DeclaredParameterEnvironmentTest {

    @Test
    fun `the body reads the delivered value and the default of a declared parameter through env`() {
        var delivered: String? = null
        var byDefault: String? = null

        PipelineInputs.of(mapOf("TARGET" to "prod")).pipeline(host()) {
            parameters {
                string("TARGET", defaultValue = "staging")
                string("PROFILE", defaultValue = "quick")
            }
            delivered = env("TARGET")
            byDefault = env("PROFILE")
        }

        assertEquals("prod", delivered, "env reads the delivered value of the declared parameter")
        assertEquals("quick", byDefault, "env reads the default of a declared parameter")
    }

    @Test
    fun `a declared parameter wins over a variable of the process with the same name`() {
        var declared: String? = null
        var hostOnly: String? = null

        PipelineInputs.EMPTY.pipeline(
            host(mapOf("TARGET" to "from-process", "HOST_ONLY" to "from-process")),
        ) {
            parameters { string("TARGET", defaultValue = "from-param") }
            declared = env("TARGET")
            hostOnly = env("HOST_ONLY")
        }

        assertEquals(
            "from-param",
            declared,
            "the declared parameter wins the collision with the process environment",
        )
        assertEquals(
            "from-process",
            hostOnly,
            "a name that is not a declared parameter still reads the process environment",
        )
    }

    @Test
    fun `a stage declaration wins over the exported parameter in env and not in paramValue`() {
        var read: String? = null
        var typed: ParameterValue? = null

        PipelineInputs.of(mapOf("TARGET" to "from-param")).pipeline(host()) {
            parameters { string("TARGET", defaultValue = "default") }
            stages {
                stage("build") {
                    environment { env("TARGET", "from-stage") }
                    read = env("TARGET")
                    typed = paramValue("TARGET")
                }
            }
        }

        assertEquals(
            "from-stage",
            read,
            "the stage's environment wins over the exported parameter by scope",
        )
        assertEquals(
            ParameterValue.Text("from-param"),
            typed,
            "environment { } changes the env view and does NOT rewrite the typed parameter",
        )
    }

    @Test
    fun `a stage that declares no environment reads the declared parameter over the process`() {
        var declared: String? = null
        var hostOnly: String? = null

        PipelineInputs.of(mapOf("TARGET" to "from-param")).pipeline(
            host(mapOf("TARGET" to "from-process", "HOST_ONLY" to "from-process")),
        ) {
            parameters { string("TARGET", defaultValue = "default") }
            stages {
                stage("build") {
                    declared = env("TARGET")
                    hostOnly = env("HOST_ONLY")
                }
            }
        }

        assertEquals(
            "from-param",
            declared,
            "a stage that declares no environment reads the declared parameter, not the process",
        )
        assertEquals(
            "from-process",
            hostOnly,
            "a name that is not a declared parameter still reads the process environment",
        )
    }

    @Test
    fun `a pipeline declaration wins over the exported parameter in env`() {
        var read: String? = null

        PipelineInputs.of(mapOf("TARGET" to "from-param")).pipeline(host()) {
            environment { env("TARGET", "from-pipeline") }
            parameters { string("TARGET", defaultValue = "default") }
            read = env("TARGET")
        }

        assertEquals(
            "from-pipeline",
            read,
            "the pipeline's environment declaration wins over the exported parameter",
        )
    }

    @Test
    fun `an absent parameter reads null and the empty text reads the empty text`() {
        var empty: String? = null
        var absent: String? = null

        PipelineInputs.of(mapOf("EMPTY" to "")).pipeline(host()) {
            parameters {
                string("EMPTY", required = false)
                string("ABSENT", required = false)
            }
            empty = env("EMPTY")
            absent = env("ABSENT")
        }

        assertEquals("", empty, "the empty text is a value and env answers the empty text")
        assertNull(absent, "the absent parameter was not provisioned and env answers null")
    }

    @Test
    fun `a parameter declared after the read is not declared while the read happens`() {
        var read: String? = null

        PipelineInputs.of(mapOf("LATE" to "from-run")).pipeline(host()) {
            read = env("LATE")
            parameters { string("LATE", defaultValue = "default") }
        }

        assertNull(
            read,
            "the declaration is the one collected so far: a parameter declared after the read " +
                "is not declared while the read happens",
        )
    }

    private fun host(env: Map<String, String> = emptyMap()): MapRuntimeConfig =
        MapRuntimeConfig(env = env, properties = emptyMap())
}
