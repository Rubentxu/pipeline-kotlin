package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.ExecutionContext
import dev.rubentxu.pipeline.v2.domain.StageBody
import dev.rubentxu.pipeline.v2.domain.StageId
import dev.rubentxu.pipeline.v2.domain.StageNode
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DefaultEffectReplayPolicy
import dev.rubentxu.pipeline.v2.domain.step.ExecutionContextPatch
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceOwnership
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironment
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.runtime.RunConfigurationOutcome
import dev.rubentxu.pipeline.v2.runtime.RunPolicy
import dev.rubentxu.pipeline.v2.runtime.RuntimeWorkspaceTransport
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.SandboxProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

/**
 * The export of the effective parameters of a run into the environment of its steps.
 *
 * ## The guarantee under trial
 *
 * Every effective parameter is exported WHOLE under its own name, in a deterministic order;
 * the export never truncates a name or a value to fit a limit, refuses BY NAME the values the
 * environment cannot carry, is laid OVER the configuration of the run (the declared parameter
 * wins the collision) and is laid UNDER the script's `environment { }` and `withEnv` scopes
 * (which win by scope).
 *
 * ## What this instrument cannot see
 *
 * The process of a step and the child of the service: the integration lane observes what a real
 * shell and a real child see. This lane observes the projection and the composition, which is
 * where the guarantee lives.
 */
class ParameterEnvironmentTest {

    @Test
    fun `the same effective values always project to the same environment`() {
        val first = exported(
            linkedMapOf("TARGET" to "prod", "DRY_RUN" to "true", "REGION" to "eu"),
        )
        val second = exported(
            linkedMapOf("REGION" to "eu", "TARGET" to "prod", "DRY_RUN" to "true"),
        )

        assertEquals(first, second, "the same effective values produce the same environment")
        assertEquals(
            listOf("DRY_RUN", "REGION", "TARGET"),
            first.keys.toList(),
            "the canonical order is sorted by variable name, independent of the input order",
        )
        assertEquals("prod", first["TARGET"], "every parameter is exported under its own name")
        assertEquals("true", first["DRY_RUN"], "a boolean is exported as its canonical text")
    }

    @Test
    fun `a long name and a long value are exported whole and never truncated`() {
        val longName = "LONG_" + "N".repeat(95)
        val longValue = "v".repeat(4096)

        val environment = exported(mapOf(longName to longValue))

        assertEquals(
            longValue,
            environment[longName],
            "a value longer than the configuration channel's limit is exported whole, never cut",
        )
        assertEquals(
            longValue.length,
            environment.getValue(longName).length,
            "the exported value has the whole length it was given",
        )
        assertEquals(
            setOf(longName),
            environment.keys,
            "a long name is exported whole under the name it was declared with",
        )
    }

    @Test
    fun `a value carrying a NUL is refused by name and never truncated`() {
        val outcome = ParameterEnvironment.export(
            RunParameterValues.of(mapOf("TARGET" to "before\u0000after")),
        )

        val refused = assertInstanceOf(
            ParameterEnvironmentOutcome.Refused::class.java,
            outcome,
            "a value the launcher cannot hand to a process is refused, not silently dropped",
        )
        assertEquals("TARGET", refused.parameter, "the refusal names the parameter")
        assertEquals("the-parameter-value-has-a-nul", refused.reason)
        assertFalse(
            refused.detail.contains("before"),
            "the refusal does not echo the value: ${refused.detail}",
        )
    }

    @Test
    fun `the names the environment cannot carry are refused by name`() {
        val cases = listOf(
            "PATH" to "the-parameter-name-is-a-path-anchor",
            "JAVA_HOME" to "the-parameter-name-is-a-path-anchor",
            "M2_HOME" to "the-parameter-name-is-a-path-anchor",
            "LD_PRELOAD" to "the-parameter-name-is-denied",
            "PIPELINE_TARGET" to "the-parameter-name-is-reserved",
            "PIPELINEK_TARGET" to "the-parameter-name-is-reserved",
            "DURABLE_SH_X" to "the-parameter-name-is-reserved",
            "not-a-name" to "the-parameter-name-is-not-legal",
        )
        for ((name, reason) in cases) {
            val outcome = ParameterEnvironment.export(RunParameterValues.of(mapOf(name to "value")))
            val refused = assertInstanceOf(
                ParameterEnvironmentOutcome.Refused::class.java,
                outcome,
                "'$name' cannot reach the environment and must be refused, not dropped",
            )
            assertEquals(name, refused.parameter, "the refusal names '$name'")
            assertEquals(reason, refused.reason, "the refusal says why '$name' was refused")
            assertFalse(
                refused.detail.contains("value"),
                "the refusal does not echo the value of '$name': ${refused.detail}",
            )
        }
    }

    @Test
    fun `an absent parameter is exported nowhere and the empty text is a defined empty value`() {
        val outcome = ParameterEnvironment.export(RunParameterValues.of(mapOf("EMPTY" to "")))

        val accepted = assertInstanceOf(ParameterEnvironmentOutcome.Accepted::class.java, outcome)
        assertEquals(
            mapOf("EMPTY" to ""),
            accepted.environment,
            "the empty text is an entry with an empty value; an absent parameter has no entry",
        )
        assertTrue(
            "ABSENT" !in accepted.environment,
            "a parameter that carries no effective value is not in the carrier and is exported nowhere",
        )
    }

    @Test
    fun `the exported parameter is laid over the configuration and the script scopes win by scope`() {
        val base = canonicalShellOptions(
            policy(
                configuration = mapOf("TARGET" to "from-config", "BUILD_PROFILE" to "release"),
                parameters = mapOf("TARGET" to "from-param"),
            ),
        )

        assertEquals(
            "from-param",
            base.env["TARGET"]?.materialize(),
            "the declared parameter wins the collision with the configuration channel",
        )
        assertEquals(
            "release",
            base.env["BUILD_PROFILE"]?.materialize(),
            "a configuration entry the parameter does not name survives the export",
        )

        val stage = stageWith(environment = mapOf("TARGET" to "from-stage")).projectShellOptions(base)
        assertEquals(
            "from-stage",
            stage.env["TARGET"]?.materialize(),
            "the stage's environment wins over the exported parameter by scope",
        )

        val patched = projectInvocationPatch(
            ExecutionContext.EMPTY,
            stage,
            ExecutionContextPatch.Environment(mapOf("TARGET" to "from-with-env")),
        )
        val options = assertInstanceOf(
            InvocationPatchProjection.Applied::class.java,
            patched,
        ).shOptions
        assertEquals(
            "from-with-env",
            options.env["TARGET"]?.materialize(),
            "the withEnv scope wins over the stage and over the exported parameter",
        )
    }

    @Test
    fun `a stage that does not name the parameter keeps the exported value`() {
        val base = canonicalShellOptions(policy(parameters = mapOf("TARGET" to "from-param")))
        val stage = stageWith(environment = mapOf("OTHER" to "from-stage")).projectShellOptions(base)

        assertEquals(
            "from-param",
            stage.env["TARGET"]?.materialize(),
            "the exported parameter reaches the steps the stage did not speak for",
        )
        assertEquals(
            "from-stage",
            stage.env["OTHER"]?.materialize(),
            "the stage's own variable reaches its steps",
        )
    }

    @Test
    fun `a run policy that carries a non exportable parameter fails closed by name`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            canonicalShellOptions(policy(parameters = mapOf("PATH" to "/tmp")))
        }

        assertTrue(
            refusal.message.orEmpty().contains("PATH"),
            "the composition refuses the export by name: ${refusal.message}",
        )
    }

    private fun exported(values: Map<String, String>): Map<String, String> {
        val outcome = ParameterEnvironment.export(RunParameterValues.of(values))
        return assertInstanceOf(ParameterEnvironmentOutcome.Accepted::class.java, outcome).environment
    }

    private fun stageWith(environment: Map<String, String>): StageNode = StageNode(
        id = StageId("stage-1"),
        name = "stage",
        environment = EnvironmentSpec(environment),
        body = StageBody.Steps(emptyList()),
    )

    private fun policy(
        configuration: Map<String, String> = emptyMap(),
        parameters: Map<String, String> = emptyMap(),
    ): RunPolicy {
        val accepted = RunConfiguration.of(configuration)
        val values = assertInstanceOf(RunConfigurationOutcome.Accepted::class.java, accepted).configuration
        return RunPolicy(
            clock = FixedClock,
            idGenerator = SequentialIdGenerator(),
            effectReplayPolicy = DefaultEffectReplayPolicy(),
            controlDirRoot = CONTROL_ROOT,
            sandboxProfile = SandboxProfile.NONE,
            workspace = RuntimeWorkspaceTransport(base = null, ownership = WorkspaceOwnership.PIPELINEK),
            credentialProvider = null,
            withCredentialsExecutor = null,
            allowNetwork = false,
            secretPatternRegistry = SecretPatternRegistry(),
            configuration = values,
            parameters = RunParameterValues.of(parameters),
        )
    }

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    private companion object {
        val CONTROL_ROOT: Path = Path.of("/nonexistent-control-root")
    }
}
