package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The conditions of a run, evaluated over the values the CARRIER holds.
 *
 * ## The guarantee under trial
 *
 * A run that keeps its identity keeps the values it was started with, and the conditions of
 * its declaration are evaluated over THOSE values: a resumed invocation that delivers nothing
 * rebuilds the plan the run was started with, and a resumed invocation that delivers other
 * values is refused by name before anything of that invocation happens. The condition of a
 * parameter is read from the carrier and never from the invocation that reaches the run.
 */
class ConditionalCarrierTest {

    private val declaration = listOf(
        ParameterSpec(name = "mode", type = RunInputs.TYPE_STRING, required = false),
        ParameterSpec(
            name = "token",
            type = RunInputs.TYPE_STRING,
            required = true,
            requiredIf = ParameterCondition.Comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("secure"),
            ),
        ),
    )

    @Test
    fun `a resumed run evaluates the conditions over the values the carrier recorded`(
        @TempDir root: Path,
    ) {
        val control = root.resolve("control")
        RunInputsCarrier.record(control, "run-1", mapOf("mode" to "secure"))

        val resolved = RunInputsCarrier.resolve(flags(), control, "run-1", reused = true)

        assertEquals(
            mapOf("mode" to "secure"),
            resolved,
            "the values of the run are the ones it was started with",
        )
        val refused = runCatching { RunParameters.of(resolved, declaration) }.exceptionOrNull()
        assertNotNull(
            refused,
            "the condition holds over the value the carrier recorded and the token is required",
        )
        val message = (refused as CommandRefused).exit.message
        assertTrue(
            message.contains("the-parameter-is-missing"),
            "the refusal names the rule: $message",
        )
    }

    @Test
    fun `a resumed invocation that delivers other values is refused by name`(@TempDir root: Path) {
        val control = root.resolve("control")
        RunInputsCarrier.record(control, "run-1", mapOf("mode" to "secure"))

        val refused = runCatching {
            RunInputsCarrier.resolve(
                flags(parameters = mapOf("mode" to "insecure")),
                control,
                "run-1",
                reused = true,
            )
        }.exceptionOrNull()

        assertNotNull(refused, "a resumed invocation changed the values of the run")
        val message = (refused as CommandRefused).exit.message
        assertTrue(message.contains("mode"), "the refusal names the parameter: $message")
        assertTrue(
            message.contains("--rerun"),
            "the refusal names the way out: $message",
        )
    }

    @Test
    fun `a run that was started with a value the condition refuses is refused by that rule`(
        @TempDir root: Path,
    ) {
        val control = root.resolve("control")
        RunInputsCarrier.record(control, "run-1", mapOf("mode" to "fast"))

        val resolved = RunInputsCarrier.resolve(flags(), control, "run-1", reused = true)

        val inputs = RunParameters.of(resolved, declaration)
        assertEquals(
            mapOf("mode" to "fast"),
            inputs.values,
            "the condition does not hold and the parameter is not required",
        )
    }

    /**
     * The flags of an invocation that delivers [parameters].
     */
    private fun flags(parameters: Map<String, String> = emptyMap()): CliFlags = CliFlags(
        command = CliCommand.RUN,
        dbPath = null,
        durableRunPolicy = DurableRunPolicy.ReusePriorRun,
        scriptPath = "build.kts",
        runInputsPath = null,
        parameters = parameters,
    )
}
