package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * The construction of the registry-addressed and builtin terminal steps
 * from their already-read facts.
 *
 * ## The guarantee under trial
 *
 * Every factory builds the step its direct constructor builds, field for
 * field, defaults included, and a step addressed by a plugin key carries
 * that key and its encoded input untouched: a key no registered definition
 * owns stays a registry step under its own key, and the registry path never
 * turns into a builtin step. The branches of a parallel body keep the
 * order they were supplied in.
 *
 * ## Why the instrument is this cheap
 *
 * A step is plain data: the rows build steps and read them back, with no
 * store, no file and no clock. The expected values are written as direct
 * constructions, so the table compares the moved construction against
 * the shape that was there before it moved.
 */
class StepRegistryLookupTest {

    private val key = PluginStepId("example.contract")
    private val input = EncodedStepValue("{\"kind\":\"contract\"}")
    private val body = listOf<StepSpec>(StepSpec.Echo("inside"))

    @Test
    fun `each factory builds the step its direct constructor builds`() {
        assertEquals(
            StepSpec.RegistryStepSpec(stepKey = key, schemaVersion = "dsl-v1", encodedInput = input),
            StepRegistryLookup.registryStep(stepKey = key, encodedInput = input),
        )
        assertEquals(
            StepSpec.RegistryStepSpec(stepKey = key, schemaVersion = "other-v2", encodedInput = input),
            StepRegistryLookup.registryStep(stepKey = key, encodedInput = input, schemaVersion = "other-v2"),
        )
        assertEquals(
            StepSpec.RegistryBlockSpec(stepKey = key, schemaVersion = "dsl-v1", encodedInput = input, body = body),
            StepRegistryLookup.registryBlock(stepKey = key, encodedInput = input, body = body),
        )
        assertEquals(StepSpec.Echo(text = "hello"), StepRegistryLookup.echo(text = "hello"))
        assertEquals(
            StepSpec.Shell(command = "make test", isScriptBlock = false, returnStdout = false),
            StepRegistryLookup.shell(command = "make test"),
        )
        assertEquals(
            StepSpec.Shell(command = "a\nb", isScriptBlock = true, returnStdout = true),
            StepRegistryLookup.shell(command = "a\nb", isScriptBlock = true, returnStdout = true),
        )
        assertEquals(
            StepSpec.Error(message = "boom", failureKind = FailureKind.USER),
            StepRegistryLookup.error(message = "boom"),
        )
        assertEquals(
            StepSpec.Error(message = "boom", failureKind = FailureKind.INFRASTRUCTURE),
            StepRegistryLookup.error(message = "boom", failureKind = FailureKind.INFRASTRUCTURE),
        )
        assertEquals(StepSpec.Sleep(seconds = 5), StepRegistryLookup.sleep(seconds = 5))
    }

    @Test
    fun `an unknown plugin identifier is carried as a registry step, never a builtin`() {
        val unknown = PluginStepId("acme.unregistered")
        val built = StepRegistryLookup.registryStep(stepKey = unknown, encodedInput = input)
        assertEquals(
            StepSpec.RegistryStepSpec(stepKey = unknown, schemaVersion = "dsl-v1", encodedInput = input),
            built,
        )
        assertEquals(unknown, built.stepKey)
        assertEquals("registryStep", built.name)
        assertEquals("registry", built.type)
        assertFalse(built is StepSpec.Echo)
        assertFalse(built is StepSpec.Shell)

        val builtinLooking = StepRegistryLookup.registryStep(
            stepKey = PluginStepId("core.echo"),
            encodedInput = input,
        )
        assertEquals(PluginStepId("core.echo"), builtinLooking.stepKey)
        assertEquals(input, builtinLooking.encodedInput)
        assertFalse(builtinLooking is StepSpec.Echo)
    }

    @Test
    fun `parallel and its branches preserve nesting and order`() {
        val branches = listOf(
            StepRegistryLookup.branch(name = "left", steps = body),
            StepRegistryLookup.branch(name = "right", steps = listOf(StepSpec.Sleep(seconds = 1))),
        )
        val built = StepRegistryLookup.parallel(branches = branches)
        assertEquals(
            StepSpec.Parallel(
                branches = listOf(
                    StepSpec.BranchSpec(name = "left", steps = body),
                    StepSpec.BranchSpec(name = "right", steps = listOf(StepSpec.Sleep(seconds = 1))),
                ),
            ),
            built,
        )
        assertEquals(listOf("left", "right"), built.branches.map { it.name })
    }

    @Test
    fun `the sequence declares through the lookup the steps it declared before`() {
        val sequence = StepSequence()
        sequence.echo("hello")
        sequence.shell("make test")
        sequence.error("boom", FailureKind.USER)
        sequence.sleep(5)
        assertEquals(
            listOf(
                StepSpec.Echo(text = "hello"),
                StepSpec.Shell(command = "make test", isScriptBlock = false, returnStdout = false),
                StepSpec.Error(message = "boom", failureKind = FailureKind.USER),
                StepSpec.Sleep(seconds = 5),
            ),
            sequence.capture(),
        )
    }
}
