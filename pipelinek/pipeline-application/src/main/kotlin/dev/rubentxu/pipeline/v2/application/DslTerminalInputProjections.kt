package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ShellCommand
import dev.rubentxu.pipeline.v2.domain.decideShellReturnMode
import dev.rubentxu.pipeline.v2.dsl.StepSpec
import dev.rubentxu.pipeline.v2.runtime.ArchiveArtifactsInput
import dev.rubentxu.pipeline.v2.runtime.CoreFileExistsInput
import dev.rubentxu.pipeline.v2.runtime.CoreReadFileInput
import dev.rubentxu.pipeline.v2.runtime.CoreShellInput
import dev.rubentxu.pipeline.v2.runtime.CoreWriteFileInput
import dev.rubentxu.pipeline.v2.runtime.DeleteDirInput

/**
 * The typed-input projections of the terminal steps.
 *
 * The transformation from a declared step onto its typed input is a DOMAIN
 * decision — what the step declares, including the family's own defaults —
 * and it is not the wire format, which is an ENCODING decision owned by each
 * step's codec. These projections are that domain decision, in one place;
 * [DslTerminalFamilyTranslator] delegates the encoding to the codecs.
 */
internal object DslTerminalInputProjections {

    /**
     * The compiler knows the `StepSpec.Shell -> CoreShellInput` transformation,
     * which is a DOMAIN decision (what the step declares); it does not know the
     * wire format, which is an ENCODING decision owned by [CoreShellWireCodec].
     * Pure, total, one direction, no defaults invented here: every field maps
     * verbatim.
    */
    internal fun StepSpec.Shell.toCoreShellInput(): CoreShellInput = coreShellInput(
        command = command,
        isScriptBlock = isScriptBlock,
        returnStdout = returnStdout,
    )

    /**
     * The same DOMAIN decision for a command the compiler builds itself (the
     * inlined shell wrappers): it is the declaration the DSL makes, spelled the
     * same way. `returnStdout` is the only return vocabulary the declarative
     * dialect has, so the interior's return mode is NONE or STDOUT.
    */
    internal fun coreShellInput(command: String, isScriptBlock: Boolean, returnStdout: Boolean): CoreShellInput =
        CoreShellInput(
            command = ShellCommand(
                script = command,
                returnMode = decideShellReturnMode(returnStdout = returnStdout, returnStatus = false),
            ),
            isScriptBlock = isScriptBlock,
        )

    /**
     * The compiler knows the `StepSpec.WriteFile -> CoreWriteFileInput`
     * transformation, which is a DOMAIN decision (what the step declares); it does
     * not know the wire format, which is an ENCODING decision owned by
     * [CoreWriteFileWireCodec]. Pure, total, one direction, no defaults invented
     * here: every field maps verbatim.
     *
     * The projection INHERITS the family's own invariant instead of re-deriving
     * it: [CoreWriteFileInput] refuses a blank `file`, so a pipeline that declares
     * one is refused at COMPILE time instead of producing a payload the runtime
     * would reject when the step runs. It is the same refusal, with the same
     * message, by the same authority — it only arrives earlier, at the door that
     * accepts the shape.
     */
    internal fun StepSpec.WriteFile.toCoreWriteFileInput(): CoreWriteFileInput = CoreWriteFileInput(
        file = file,
        text = text,
        encoding = encoding,
    )

    /**
     * The compiler knows the `StepSpec.ReadFile -> CoreReadFileInput`
     * transformation, which is a DOMAIN decision (what the step declares); it does
     * not know the wire format, which is an ENCODING decision owned by
     * [CoreReadFileWireCodec]. Pure, total, one direction, no defaults invented
     * here: every field maps verbatim.
     */
    internal fun StepSpec.ReadFile.toCoreReadFileInput(): CoreReadFileInput = CoreReadFileInput(
        file = file,
        encoding = encoding,
    )

    /**
     * The compiler knows the `StepSpec.FileExists -> CoreFileExistsInput`
     * transformation, which is a DOMAIN decision (what the step declares); it does
     * not know the wire format, which is an ENCODING decision owned by
     * [CoreFileExistsWireCodec]. Pure, total, one direction, no defaults invented
     * here: every field maps verbatim.
     */
    internal fun StepSpec.FileExists.toCoreFileExistsInput(): CoreFileExistsInput = CoreFileExistsInput(
        file = file,
    )

    /**
     * The compiler knows the `StepSpec.DeleteDir -> DeleteDirInput` transformation,
     * which is a DOMAIN decision (what the step declares); it does not know the
     * wire format, which is an ENCODING decision owned by
     * [CoreDeleteDirWireCodec]. Pure, total, one direction: the path maps
     * verbatim, including the family's own default of `"."`.
     */
    internal fun StepSpec.DeleteDir.toCoreDeleteDirInput(): DeleteDirInput = DeleteDirInput(path = path)
    /**
     * The compiler knows the `StepSpec.ArchiveArtifacts -> ArchiveArtifactsInput`
     * transformation, which is a DOMAIN decision (what the step declares); it does
     * not know the wire format, which is an ENCODING decision owned by
     * [CoreArchiveArtifactsWireCodec].
     *
     * The two nullable flags carry the DSL's OWN default: a `null` means "not
     * declared", and what "not declared" means is `false` — the value the DSL
     * itself passes, and the value this projection's predecessor has always
     * written. The wire carries the DECLARED boolean in both cases, so the bytes
     * do not move.
     */
    internal fun StepSpec.ArchiveArtifacts.toCoreArchiveArtifactsInput(): ArchiveArtifactsInput =
        ArchiveArtifactsInput(
            artifacts = artifacts,
            allowEmptyArchive = allowEmptyArchive ?: false,
            excludes = excludes,
            fingerprint = fingerprint ?: false,
            name = artifactName,
        )
}
