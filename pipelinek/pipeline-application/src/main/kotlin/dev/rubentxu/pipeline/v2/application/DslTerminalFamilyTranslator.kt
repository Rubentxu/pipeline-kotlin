package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.toCoreArchiveArtifactsInput
import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.toCoreDeleteDirInput
import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.toCoreFileExistsInput
import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.toCoreReadFileInput
import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.toCoreShellInput
import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.coreShellInput
import dev.rubentxu.pipeline.v2.application.DslTerminalInputProjections.toCoreWriteFileInput
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepNode
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.scm.GitScm
import dev.rubentxu.pipeline.v2.domain.scm.Scm
import dev.rubentxu.pipeline.v2.dsl.StepSpec
import dev.rubentxu.pipeline.v2.runtime.CoreArchiveArtifactsWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreDeleteDirWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreFileExistsWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreReadFileWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreShellWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreWriteFileWireCodec
import dev.rubentxu.pipeline.v2.sdk.scm.git.step.GitCheckoutInputCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val PAYLOAD_SCHEMA_VERSION = "dsl-v1"

/**
 * The translation family of the terminal steps.
 *
 * One family, one place: the opaque node a terminal step lowers to, the dispatch
 * table that writes its envelope, the delegations to the codec that owns each
 * wire format, and the typed-input projections behind them live in
 * [DslTerminalInputProjections], while the compiler keeps only the global
 * assembly and the dispatch that routes a step to its family. A family with
 * no canonical payload is refused here, by name.
 */
internal object DslTerminalFamilyTranslator {

    /**
     * Lowers a terminal step into the one canonical opaque node.
     *
     * The identity is minted ONCE here and travels into the payload encoder, so a
     * refusal can name the step the author has to look at instead of saying "some
     * step somewhere".
     */
    internal fun opaqueNode(
        step: StepSpec,
        parentToken: String,
        occurrence: Int,
        scope: IdentityScope,
    ): List<StepNode> {
        val stepId = StepId("$parentToken/${scope.tokenFor(step.name)}-$occurrence")
        return listOf(
            OpaqueStepNode(
                id = stepId,
                pluginStepId = PluginStepId("core.${step.name}"),
                payload = VersionedStepPayload(
                    PAYLOAD_SCHEMA_VERSION,
                    encodePayload(step, stepId),
                ),
            ),
        )
    }
    private fun encodePayload(step: StepSpec, stepId: StepId): String {
        // The compiler does NOT hand-write the `core.sh` wire JSON here either:
        // CoreShellWireCodec is THE single authority for that format, and the
        // bytes it writes are the ones this branch has always written.
        if (step is StepSpec.Shell) {
            return CoreShellWireCodec.encodeDeclarative(step.toCoreShellInput()).value
        }
        // The checkout is the same case: GitCheckoutInputCodec is THE single
        // authority for the `scm-git.checkout` input format, and the bytes it
        // writes are the bytes the plugin's own handler decodes.
        if (step is StepSpec.Checkout) {
            return checkoutPayload(step.scm)
        }
        // The families whose wire a codec owns are delegated the same way: the
        // compiler projects the declared step onto the typed input and the codec
        // writes the bytes. This is the ONE place that names them, so a family
        // cannot be written by hand in the table below and by its codec here.
        delegatedPayload(step)?.let { return it }
        val payload = buildJsonObject {
            put("kind", step.name)
            when (step) {
                is StepSpec.Echo -> put("text", step.text)
                is StepSpec.Error -> {
                    put("message", step.message)
                    // `failureKind` is typed, and the wire is not. `FailureKind.name` IS
                    // the historical token for every case, so this projection is byte-identical to
                    // the String it replaces — which is the point. The String that used to live
                    // here was the last place a typed decision was degraded before it was
                    // re-parsed by `CoreErrorStep`'s decoder.
                    put("failureKind", step.failureKind.name)
                }
                is StepSpec.Sleep -> put("seconds", step.seconds)

                is StepSpec.Unstable -> {
                    put("kind", "unstable")
                    put("message", step.message)
                }

                // Canonical envelope for core.pwd. The
                // CorePwdStep.inputCodec reads {"kind":"pwd","tmp":<bool>} and
                // decodes tmp=true as a PWD_TMP_TRUE_DISPOSITION failure
                // (fail-closed). The generic arm used to produce the legacy
                // {"kind":"pwd","declarativeValue":"StepSpec.Pwd(tmp=…)"} form
                // (plugin step id was correct but envelope did not carry tmp);
                // the typed decode default-tolerated absent `tmp`, which masked
                // the canonical envelope shape.
                is StepSpec.Pwd -> {
                    put("kind", "pwd")
                    put("tmp", JsonPrimitive(step.tmp))
                }
                // Canonical envelope for core.cleanWs.
                // The CoreCleanWsStep.inputCodec reads
                // {"kind":"cleanWs","deleteDirs":<bool>,"patterns":[...]}.
                // The generic arm used to produce
                // {"kind":"cleanWs","declarativeValue":"StepSpec.CleanWs(deleteDirs=…, patterns=…)"}
                // which made the typed decode fall back to defaults (empty
                // Patterns), erasing the user's glob selectors
                // Incidentally passed because `patterns=[]` is
                // its own valid default; the defect was not discriminated but
                // was structurally identical to the deleteDir / pwd family.
                // Locking the canonical envelope here closes the structural
                // class of defect, not just one symptom.
                is StepSpec.CleanWs -> {
                    put("kind", "cleanWs")
                    put("deleteDirs", JsonPrimitive(step.deleteDirs))
                    put("patterns", JsonArray((step.patterns ?: emptyList()).map { JsonPrimitive(it) }))
                }
                // `StepSpec.Checkout` has NO branch here, on purpose. Its payload
                // is the SCM plugin's codec's bytes, and the early return in
                // `encodePayload` is the only path that produces them: a branch in
                // this table would be a SECOND writer of a format that already has
                // one owner, and the two would be free to disagree.
                // Canonical envelope for core.load.
                // core.load is DEFERRED + UNSUPPORTED (no CoreLoadStep exists,
                // admission fail-closes); the envelope must still be canonical
                // because the field shape is the contract — `{"kind":"load",
                // "path":<str>}`. The body of `load(path)` is a path reference,
                // not a nested block, so this branch lives in encodePayload and
                // NOT in the block family payload (no `BlockStepNode` body to project).
                is StepSpec.Load -> {
                    put("kind", "load")
                    put("path", step.path)
                }
                // Canonical envelope for core.ansiColor.
                // The step is body-aware; the nested `steps` are lowered
                // recursively by the canonical `stepNodes` machinery and live
                // inside a [BlockStepNode] body — the envelope itself carries
                // only the color-map name. core.ansiColor has no production
                // Step key today; the envelope is kept canonical so any future
                // adapter that consumes it (Jenkins ansiColor plugin shape) can
                // decode deterministically.
                is StepSpec.AnsiColor -> {
                    put("kind", "ansiColor")
                    put("colorMapName", step.colorMapName)
                }
                // Canonical envelope for core.node: the agent label and NOTHING
                // else. NO registered definition owns that key, so the canonical
                // admission refuses the step: the node of Jenkins is the
                // `agent` directive here, and a directive is not a step. The node
                // lowers to an OPAQUE step, so the inner `steps` do not travel:
                // the envelope carries only the agent label.
                // Jenkins `node(label?: String) { block }`.
                is StepSpec.NodeNoOp -> {
                    put("kind", "node")
                    step.label?.let { put("label", it) }
                }
                else -> refuseWithoutCanonicalPayload(step, stepId)
            }
        }
        return Json.encodeToString(JsonObject.serializer(), payload)
    }

    /**
     * The families whose wire a codec already owns, delegated in ONE place.
     *
     * The compiler does NOT hand-write these envelopes: for each family the codec
     * is THE single authority for the format, and the compiler projects the
     * declared step onto the typed input and delegates the ENCODING to that codec.
     * The bytes are the ones this table has always written, so no durable body
     * identity moves.
     *
     * A family that reaches the `null` of this function has no codec to delegate
     * to, and its envelope is written by the dispatch table of [encodePayload] —
     * with the reasons that table carries.
     *
     * The `writeFile` family is NOT in this table on purpose: its producer is
     * [writeFileNode], which mints a different plugin key (`core.file.writeFile`)
     * and therefore does not travel through [encodePayload]. An arm here would be
     * a writer that never writes, and a writer that never writes can disagree with
     * the live one for ever without anything noticing — which is exactly the
     * defect this delegation retires.
     */
    private fun delegatedPayload(step: StepSpec): String? = when (step) {
        is StepSpec.ReadFile -> CoreReadFileWireCodec.encode(step.toCoreReadFileInput()).value
        is StepSpec.FileExists -> CoreFileExistsWireCodec.encode(step.toCoreFileExistsInput()).value
        is StepSpec.DeleteDir -> CoreDeleteDirWireCodec.encode(step.toCoreDeleteDirInput()).value
        is StepSpec.ArchiveArtifacts ->
            CoreArchiveArtifactsWireCodec.encode(step.toCoreArchiveArtifactsInput()).value
        else -> null
    }

    @Suppress(
        "CyclomaticComplexMethod",
        "reason: dispatch table over a closed StepSpec hierarchy — one branch " +
            "per StepSpec subtype, each naming the canonical envelope of its " +
            "core Step. Splitting the table would scatter one envelope per " +
            "file and make the shape of a Step unreadable in one place."
    )

    /**
     * A DSL variant with NO canonical payload is refused, not invented.
     *
     * ## WHY A REFUSAL AND NOT A `declarativeValue`
     *
     * The arm this replaces wrote `step.toString()` into the payload. That string
     * is not a wire format: it is a note about a shape, carried as if it were
     * data. The run then failed LATER, in the canonical admission analysis,
     * with a message about a plugin id nobody registered -- so the author never
     * learned that the shape they wrote has no lowering at all.
     *
     * A refusal arrives BEFORE the run, and it says the three things the author
     * needs: the TYPE of the variant, the STEP it was written in, and the REASON
     * it cannot be lowered. `compileOrRefuse` prints the message verbatim as
     * `Error: <message>` and exits 1, so the author reads the reason instead of
     * a stack trace.
     *
     * ## WHY THE STEP ID TRAVELS IN
     *
     * The identity is minted by the caller, because only the caller knows the
     * scope and the occurrence. Without it the message could only name the
     * variant, and a pipeline that uses the same shape twice would leave the
     * author guessing which one was refused.
     *
     * @param step the variant that reached the arm with no lowering.
     * @param stepId the identity the compiler minted for it.
     * @throws IllegalStateException always: this function has no other outcome.
     */
    private fun refuseWithoutCanonicalPayload(step: StepSpec, stepId: StepId): Nothing =
        error(
            "the DSL variant '${step::class.simpleName ?: step.type}' (type '${step.type}') " +
                "at step '${stepId.value}' has no canonical payload: the compiler refuses " +
                "to invent one, because a payload the runtime cannot read is a step that " +
                "only fails when the run reaches it",
        )

    /**
     * The typed node for a `writeFile`, built in ONE place.
     *
     * The stage level and the workflow-control scope level project the SAME
     * capability through this function: one plugin step id, one payload schema
     * version, one payload vocabulary. A second construction site would be a
     * second authority for writing files.
     *
     * The ENCODING is not this function's decision either: [CoreWriteFileWireCodec]
     * is THE single authority for the `core.file.writeFile` wire format, and the
     * bytes it writes are the bytes this node has always carried, so no durable
     * body identity moves.
     */
    internal fun writeFileNode(step: StepSpec.WriteFile, stepId: String): OpaqueStepNode =
        OpaqueStepNode(
            id = StepId(stepId),
            pluginStepId = PluginStepId("core.file.writeFile"),
            payload = VersionedStepPayload(
                PAYLOAD_SCHEMA_VERSION,
                CoreWriteFileWireCodec.encode(step.toCoreWriteFileInput()).value,
            ),
        )

    /**
     * Pre-compiler rewrite for unstable(message).
     * Produces a linear sequence of 2 nodes:
     * 1. `core.emit.event(kind="StageMarkedUnstable", message)` — marks the stage
     * 2. `core.sh("exit 0")` — ensures the step exits 0 so pipeline continues
*/
    internal fun rewriteUnstable(
        message: String,
        parentToken: String,
        occurrence: Int,
    ): List<StepNode> = listOfNotNull(
        emitStep(
            stepId = "$parentToken/unstable-$occurrence",
            eventKind = "StageMarkedUnstable",
            payload = buildJsonObject {
                put("message", message)
            },
        ),
        OpaqueStepNode(
            id = StepId("$parentToken/unstable-exit-0-$occurrence"),
            pluginStepId = PluginStepId("core.sh"),
            payload = VersionedStepPayload(
                PAYLOAD_SCHEMA_VERSION,
                shellPayload("exit 0", isScriptBlock = false, returnStdout = false),
            ),
        ),
    )
    private fun emitStep(stepId: String, eventKind: String, payload: JsonObject): OpaqueStepNode {
        val payloadMap = payload.entries.associate { it.key to it.value.jsonPrimitive.contentOrNull }
        return OpaqueStepNode(
            id = StepId(stepId),
            pluginStepId = PluginStepId("core.emit.event"),
            payload = VersionedStepPayload(
                PAYLOAD_SCHEMA_VERSION,
                emitEventPayload(eventKind, payloadMap),
            ),
        )
    }
    private fun emitEventPayload(kind: String, fields: Map<String, String?>): String {
        val obj = buildJsonObject {
            put("kind", kind)
            fields.forEach { (k, v) ->
                if (v != null) put(k, v) else put(k, JsonNull)
            }
        }
        return Json.encodeToString(JsonObject.serializer(), obj)
    }

    // MilestonePayload removed (LEGACY_REMOVED). The canonical envelope for
    // core.milestone is produced by the DSL `milestone(...)` function (scripting-api) which
    // lowers to StepSpec.RegistryStepSpec; the runtime decoder/handler is CoreMilestoneStep
    // via the registry. No compiler-side payload construction needed.
    /**
     * The compiler does NOT hand-write the `core.sh` wire JSON.
     * [CoreShellWireCodec] is THE single authority for that format: the compiler
     * knows the DOMAIN decision (which command, whether it is a script block, and
     * whether stdout is returned) and delegates the ENCODING to the codec. The
     * bytes are the ones this function has always written, so no durable body
     * identity moves.
    */
    private fun shellPayload(command: String, isScriptBlock: Boolean, returnStdout: Boolean): String =
        CoreShellWireCodec.encodeDeclarative(coreShellInput(command, isScriptBlock, returnStdout)).value
    /**
     * The payload of a checkout step: the bytes the SCM plugin's OWN codec writes.
     *
     * The compiler does not translate the carrier field by field. It projects the
     * domain's [GitScm] onto the codec that owns the format, so the bytes a
     * checkout built by the core DSL carries are the SAME bytes the plugin's own
     * façade produces for the same checkout — which is what makes the two paths
     * one step instead of two spellings that can drift apart.
     *
     * The projection is EXHAUSTIVE over the sealed [Scm] family on purpose. A
     * second kind of SCM breaks this compilation instead of falling into a
     * default that would compile somebody else's checkout with the wrong
     * defaults and a URL nobody declared.
     */
    internal fun checkoutPayload(scm: Scm): String {
        val git: GitScm = when (scm) {
            is GitScm -> scm
        }
        return GitCheckoutInputCodec.encode(git).value
    }
}
