package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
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

        val resolved = RunInputsCarrier.admitted(flags(), control, "run-1", historical = false)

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
            RunInputsCarrier.admitted(
                flags(parameters = mapOf("mode" to "insecure")),
                control,
                "run-1",
                historical = false,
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

        val resolved = RunInputsCarrier.admitted(flags(), control, "run-1", historical = false)

        val inputs = RunParameters.of(resolved, declaration)
        assertEquals(
            mapOf("mode" to "fast"),
            inputs.values,
            "the condition does not hold and the parameter is not required",
        )
    }

    /**
     * A modern run whose record was lost is refused, never rebuilt as an empty run.
     *
     * Absence used to become an empty map here, so a resume rebuilt the plan from nothing —
     * and from whatever the script's defaults said today. The refusal names the run and the
     * way out, before any recompilation could substitute a changed default for the lost input.
     */
    @Test
    fun `a modern run without its record is refused instead of rebuilt empty`(@TempDir root: Path) {
        val control = root.resolve("control")

        val refused = runCatching {
            RunInputsCarrier.admitted(flags(), control, "run-lost", historical = false)
        }.exceptionOrNull()

        assertNotNull(refused, "a lost record was rebuilt as a run with no inputs")
        val message = (refused as CommandRefused).exit.message
        assertTrue(message.contains("run-lost"), "the refusal names the run: $message")
        assertTrue(message.contains("--rerun"), "the refusal names the way out: $message")
    }

    /**
     * A historical run carries no record legitimately and is still admitted.
     *
     * Its stored identity is a legacy one-line record that predates the carrier, so absence
     * is its true history rather than a loss: with no values delivered it resumes with none,
     * and an invocation that tries to give it values is refused by name.
     */
    @Test
    fun `a historical run without a record is admitted with no values`(@TempDir root: Path) {
        val control = root.resolve("control")

        val admitted = RunInputsCarrier.admitted(flags(), control, "run-old", historical = true)

        assertEquals(emptyMap<String, String>(), admitted, "the historical run had no inputs")

        val refused = runCatching {
            RunInputsCarrier.admitted(
                flags(parameters = mapOf("mode" to "secure")),
                control,
                "run-old",
                historical = true,
            )
        }.exceptionOrNull()

        assertNotNull(refused, "a historical run accepted values it was never started with")
        val message = (refused as CommandRefused).exit.message
        assertTrue(message.contains("run-old"), "the refusal names the run: $message")
        assertTrue(message.contains("mode"), "the refusal names the parameter: $message")
    }

    /**
     * A saved empty set is admitted and stays distinguishable from an absent record.
     *
     * The run WAS started and recorded no values: the file exists and says so. That fact
     * admits an empty resume, while the absent record above refuses the same resume.
     */
    @Test
    fun `a saved empty set of values is admitted, unlike an absent record`(@TempDir root: Path) {
        val control = root.resolve("control")
        RunInputsCarrier.record(control, "run-1", emptyMap())

        val admitted = RunInputsCarrier.admitted(flags(), control, "run-1", historical = false)

        assertEquals(emptyMap<String, String>(), admitted, "the run was started with no values")
    }

    /**
     * An empty file is not a saved empty set: it is a record that cannot be read.
     *
     * Zero bytes carry no schema and no values, so the reader refuses the run instead of
     * the absence being quietly rebuilt as emptiness.
     */
    @Test
    fun `an empty record file is refused instead of read as no values`(@TempDir root: Path) {
        val control = root.resolve("control")
        val file = RunInputsCarrier.pathOf(control, "run-1")
        Files.createDirectories(file.parent)
        Files.writeString(file, "")

        val refused = runCatching {
            RunInputsCarrier.admitted(flags(), control, "run-1", historical = false)
        }.exceptionOrNull()

        assertNotNull(refused, "an empty record file was read as a run with no inputs")
    }

    /**
     * A record that is present but is not a readable file refuses the run.
     *
     * A directory standing where the record belongs must not take the absent path either:
     * present-but-illegible is a loss to name, not an empty run to rebuild.
     */
    @Test
    fun `a record that is not a readable file is refused`(@TempDir root: Path) {
        val control = root.resolve("control")
        Files.createDirectories(RunInputsCarrier.pathOf(control, "run-1"))

        val refused = runCatching {
            RunInputsCarrier.admitted(flags(), control, "run-1", historical = false)
        }.exceptionOrNull()

        assertNotNull(refused, "an illegible record was rebuilt as a run with no inputs")
        val message = (refused as CommandRefused).exit.message
        assertTrue(message.contains("run-1"), "the refusal names the run: $message")
        assertTrue(message.contains("--rerun"), "the refusal names the way out: $message")
    }

    /**
     * A modern record without a values field is refused, not read as empty.
     *
     * The writer always writes the field, so its absence in a recorded file is
     * an incomplete durable entry: the unknown must not become the empty set
     * a run deliberately started with, and the refusal names the rule and the
     * file instead of rebuilding the run from nothing.
     */
    @Test
    fun `a modern record without a values field is refused instead of read as empty`(
        @TempDir root: Path,
    ) {
        val control = root.resolve("control")
        val file = RunInputsCarrier.pathOf(control, "run-1")
        Files.createDirectories(file.parent)
        Files.writeString(file, """{"schema":"${RunInputsReader.SCHEMA}"}""")

        val refused = runCatching {
            RunInputsCarrier.admitted(flags(), control, "run-1", historical = false)
        }.exceptionOrNull()

        assertNotNull(refused, "a record without values was read as a run with no inputs")
        val message = (refused as CommandRefused).exit.message
        val rule = RunInputsSnapshotRefusal.TheSnapshotCarriesNoValues(file.toString())
        assertTrue(message.contains(rule.reason), "the refusal names the rule: $message")
        assertTrue(message.contains(file.toString()), "the refusal names the file: $message")
    }

    /**
     * A refused invocation neither mutates the frozen record nor echoes its values.
     *
     * The record holds the values the run was started with and keeps them
     * byte for byte when an invocation is refused for offering others; the
     * refusal names the parameter and the run, and no value crosses into it.
     */
    @Test
    fun `a refused invocation leaves the frozen record untouched and echoes no value`(
        @TempDir root: Path,
    ) {
        val control = root.resolve("control")
        val stored = "the-stored-secret-value"
        val offered = "the-offered-secret-value"
        RunInputsCarrier.record(control, "run-1", mapOf("mode" to stored))
        val file = RunInputsCarrier.pathOf(control, "run-1")
        val before = Files.readString(file)

        val refused = runCatching {
            RunInputsCarrier.admitted(
                flags(parameters = mapOf("mode" to offered)),
                control,
                "run-1",
                historical = false,
            )
        }.exceptionOrNull()

        assertNotNull(refused, "an invocation with other values was admitted")
        val message = (refused as CommandRefused).exit.message
        assertTrue(message.contains("mode"), "the refusal names the parameter: $message")
        assertTrue(message.contains("run-1"), "the refusal names the run: $message")
        assertFalse(message.contains(stored), "the refusal echoed the stored value: $message")
        assertFalse(message.contains(offered), "the refusal echoed the offered value: $message")
        assertEquals(
            before,
            Files.readString(file),
            "the refused invocation rewrote the record the run was frozen with",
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
