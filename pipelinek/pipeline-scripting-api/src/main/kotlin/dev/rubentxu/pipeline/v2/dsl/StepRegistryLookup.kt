package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue

/**
 * The owner of the construction of the steps a caller addresses by key or
 * by a builtin terminal fact, from the facts already read.
 *
 * A registry-addressed step is built from its [PluginStepId] and its already
 * encoded input: the key, the schema version and the encoded bytes travel
 * as supplied, so the step the factory builds is the step the direct
 * constructor builds. A key no registered definition owns is carried
 * untouched and refused at admission; it is never replaced by a builtin
 * step, because the registry path and the builtin steps are different
 * constructions and the choice between them is the caller's fact, not a
 * fallback this object may invent. The builtin terminal steps are built
 * from their own facts under the same rule: each named factory spells
 * exactly the fields its step occupies, defaults included.
 *
 * One construction fact lives here because several scopes stated it apart:
 * the envelope version of a registry-addressed step. This object adds no
 * validation on top of the consumer's: a fact a consumer refuses later
 * stays carried as supplied for that consumer to refuse.
 */
internal object StepRegistryLookup {

    /** Builds the step [stepKey] runs with [encodedInput] in its own vocabulary. */
    fun registryStep(
        stepKey: PluginStepId,
        encodedInput: EncodedStepValue,
        schemaVersion: String = "dsl-v1",
    ): StepSpec.RegistryStepSpec = StepSpec.RegistryStepSpec(
        stepKey = stepKey,
        schemaVersion = schemaVersion,
        encodedInput = encodedInput,
    )

    /** Builds the body-bearing step [stepKey] runs over [body]. */
    fun registryBlock(
        stepKey: PluginStepId,
        encodedInput: EncodedStepValue,
        body: List<StepSpec>,
        schemaVersion: String = "dsl-v1",
    ): StepSpec.RegistryBlockSpec = StepSpec.RegistryBlockSpec(
        stepKey = stepKey,
        schemaVersion = schemaVersion,
        encodedInput = encodedInput,
        body = body,
    )

    /** Builds the step that writes one line to the run log. */
    fun echo(text: String): StepSpec.Echo = StepSpec.Echo(text = text)

    /** Builds the shell step for [command], as the flags declare it. */
    fun shell(
        command: String,
        isScriptBlock: Boolean = false,
        returnStdout: Boolean = false,
    ): StepSpec.Shell = StepSpec.Shell(
        command = command,
        isScriptBlock = isScriptBlock,
        returnStdout = returnStdout,
    )

    /** Builds the step that fails the stage with [message]. */
    fun error(message: String, failureKind: FailureKind = FailureKind.USER): StepSpec.Error =
        StepSpec.Error(message = message, failureKind = failureKind)

    /** Builds the step that pauses the stage for [seconds]. */
    fun sleep(seconds: Long): StepSpec.Sleep = StepSpec.Sleep(seconds = seconds)

    /** Builds one named branch of a parallel body, its steps in order. */
    fun branch(name: String, steps: List<StepSpec>): StepSpec.BranchSpec =
        StepSpec.BranchSpec(name = name, steps = steps)

    /** Builds the parallel body over [branches], in the order supplied. */
    fun parallel(branches: List<StepSpec.BranchSpec>): StepSpec.Parallel =
        StepSpec.Parallel(branches = branches)
}
