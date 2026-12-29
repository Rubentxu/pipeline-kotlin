package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.CatchErrorBuildResult
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepNode
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.step.BodyOutcomeFold
import dev.rubentxu.pipeline.v2.dsl.StepSpec
import dev.rubentxu.pipeline.v2.dsl.toSpec
import dev.rubentxu.pipeline.v2.runtime.CoreInputInput
import dev.rubentxu.pipeline.v2.runtime.CoreInputWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreLockInput
import dev.rubentxu.pipeline.v2.runtime.CoreLockWireCodec
import dev.rubentxu.pipeline.v2.runtime.CoreWorkflowControlInput
import dev.rubentxu.pipeline.v2.runtime.CoreWorkflowControlWireCodec
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialBindingsPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The translation family of the body-bearing block steps.
 *
 * One family, one place: which children a scope carries (`bodySteps`), the contract
 * its payload declares (`payload`) and the typed inputs those contracts project onto
 * live here, while the compiler keeps only the global assembly and the dispatch that
 * routes a step to its family. The body itself is compiled by the caller, who owns
 * the sibling identity scopes the children mint into.
 */
internal object DslBlockFamilyTranslator {

    /**
     * Compiles a body-aware StepSpec into a canonical [BlockStepNode].
     * The body steps are compiled recursively via the supplied body compiler to produce the flat
     * canonical child sequence. The step's DECLARED shape (which context it projects,
     * which fold it applies) lives in the [dev.rubentxu.pipeline.v2.domain.StepDescriptor]
     * looked up from `StepDescriptorRegistry.standard`; the VALUES the scope declared
     * travel in the block payload.
     * BlockStepNode is the canonical representation
     * for all block-type steps. `BodyExecutionEngine` handles the body children with
     * proper per-child journal rows and context-stack restoration.
     */
    fun translate(
        step: StepSpec,
        parentToken: String,
        occurrence: Int,
        scope: IdentityScope,
        compileBody: (List<StepSpec>, String) -> List<StepNode>,
    ): List<StepNode> {
        val tokenPrefix = scope.tokenFor(step.name)
        val stepId = StepId("$parentToken/${tokenPrefix}-body-$occurrence")
        val body = compileBody(bodySteps(step), "$parentToken/${tokenPrefix}-body-$occurrence")
        return listOf(
            BlockStepNode(
                id = stepId,
                pluginStepId = PluginStepId("core.${step.name}"),
                payload = VersionedStepPayload(DslCompiledPipelineCompiler.PAYLOAD_SCHEMA_VERSION, payload(step)),
                body = body,
            )
        )
    }

    internal fun bodySteps(step: StepSpec): List<StepSpec> = when (step) {
            is StepSpec.CatchError -> step.steps
            is StepSpec.WarnError -> step.steps
            is StepSpec.TimeoutBlock -> step.steps
            is StepSpec.RetryBlock -> step.steps
            is StepSpec.Dir -> step.steps
            is StepSpec.WithCredentialsBlock -> step.steps
            is StepSpec.WithEnv -> step.steps
            is StepSpec.WithTools -> step.steps
            is StepSpec.WithEnvironment -> step.steps
            is StepSpec.Timestamps -> step.steps
            is StepSpec.WaitUntilBlock -> step.body
            // The lock body children compile like every other block
            // family member; missing this arm would silently drop the body.
            is StepSpec.Lock -> step.steps
            // Same law for the input body.
            is StepSpec.Input -> step.steps
            // The fallback used to be `emptyList()`, which compiled a body-bearing Step
            // with NO children and no complaint. A family that reaches this arm has no
            // canonical body, so the compilation refuses instead of shipping an empty
            // scope that would silently swallow its own content.
            else -> error(
                "Step '${step.name}' has no canonical body. A body-bearing Step must declare " +
                    "its children; refusing to compile a scope with an empty body.",
            )
    }

    fun payload(step: StepSpec): String = when (step) {
        // A control scope carries its contract in the payload and its children in the
        // body. The compiler does NOT hand-write that JSON: CoreWorkflowControlWireCodec
        // is THE single authority for the format, the same law as core.lock, core.input
        // and core.waitUntil. Before the cut this table had no arm for the control
        // families at all and answered `{}`, so the scope's declared result travelled
        // nowhere and the compiler had to invent a shell script to carry it.
        is StepSpec.CatchError ->
            CoreWorkflowControlWireCodec.encode(step.toCoreWorkflowControlInput()).value
        is StepSpec.WarnError ->
            CoreWorkflowControlWireCodec.encode(step.toCoreWorkflowControlInput()).value
        is StepSpec.Dir -> Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("kind", "dir")
            put("path", step.path)
        })
        is StepSpec.Timestamps -> Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("kind", "timestamps")
        })
        is StepSpec.WithEnv -> Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("kind", "withEnv")
            put("overrides", JsonArray(step.overrides.map { JsonPrimitive(it) }))
        })
        // The payload carries the requirements and nothing else: no location
        // is fabricated while compiling, because which release is installed,
        // and where, is answered by the machine that runs the body.
        is StepSpec.WithTools -> Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("kind", "withTools")
            put(
                "tools",
                JsonArray(
                    step.requirements.map { requirement ->
                        buildJsonObject {
                            put("name", requirement.name)
                            put("version", requirement.version)
                            requirement.digest?.let { put("digest", it.value) }
                        }
                    },
                ),
            )
        })
        // The payload carries the reference and nothing else: a name and its
        // pins. The definition it names is resolved when the body starts, so
        // no variable value and no credential reference the author never
        // wrote travels in the plan.
        is StepSpec.WithEnvironment -> Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("kind", "withEnvironment")
            put("name", step.reference.name)
            step.reference.revision?.let { put("revision", it) }
            step.reference.lock?.let { put("lock", it.value) }
        })
        is StepSpec.WithCredentialsBlock -> CredentialBindingsPayload.encode(
            step.bindings.map { it.toSpec() },
        )
        // Core.retry projects its contract (attempt count) into the
        // payload so the durable coordinator can loop body attempts without
        // Interpreting StepSpec. Only maxAttempts is consumed (audit: the
        // retrofit retry policy's baseMs/jitterMs had no runtime consumer and
        // the surface was removed; the block form projects count only).
        // Core.timeout projects its deadline into the payload so the
        // durable coordinator can budget child dispatches without interpreting
        // StepSpec. Unit: DSL produces SECONDS/MINUTES/HOURS (Jenkins time/unit).
        is StepSpec.TimeoutBlock -> {
            val seconds = when (step.unit.uppercase()) {
                "SECONDS", "SECOND" -> step.time
                "MINUTES", "MINUTE" -> Math.multiplyExact(step.time, 60L)
                "HOURS", "HOUR" -> Math.multiplyExact(step.time, 3600L)
                else -> error("Unsupported timeout unit '${step.unit}' for core.timeout")
            }
            Json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("kind", "timeout")
                put("seconds", seconds)
            })
        }
        is StepSpec.RetryBlock -> Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("kind", "retry")
            put("maxAttempts", step.count)
        })
        // The compiler does NOT hand-write the waitUntil block
        // wire JSON. CoreWaitUntilWireCodec is THE single authority for that format,
        // The same law as core.lock and core.input. The encoder
        // is byte-identical to the JSON this branch used to build, so no durable
        // body identity moves (BodyStructureDigest appends the payload string).
        is StepSpec.WaitUntilBlock ->
            CoreWaitUntilWireCodec.encode(step.toCoreWaitUntilInput()).value
        // The compiler does NOT hand-write the core.lock wire JSON.
        // CoreLockWireCodec is THE single authority for that format; this is the
        // divergence core.sh suffered (kind=sh|shell, command|script) refused in
        // advance.
        is StepSpec.Lock -> CoreLockWireCodec.encode(step.toCoreLockInput()).value
        // Same single-authority law as core.lock. The compiler knows
        // the StepSpec.Input -> CoreInputInput transformation (a DOMAIN decision)
        // and delegates the ENCODING to CoreInputWireCodec.
        is StepSpec.Input -> CoreInputWireCodec.encode(step.toCoreInputInput()).value
        // The fallback used to be `"{}"`, an EMPTY contract that no reader could
        // distinguish from a family that had nothing to declare. Every body-bearing
        // family has an arm above; one that reaches this arm has no canonical
        // contract, and the compilation refuses instead of shipping one.
        else -> error(
            "Step '${step.name}' has no canonical block contract. A body-bearing Step must " +
                "declare its payload; refusing to compile one with an empty contract.",
        )
    }

    /**
     * The compiler knows the `StepSpec.CatchError -> CoreWorkflowControlInput`
     * transformation, which is a DOMAIN decision (what the scope declares); it does not
     * know the wire format, which is an ENCODING decision owned by
     * [CoreWorkflowControlWireCodec]. Pure, total, one direction.
     *
     * The two defaults are POLICY, inherited verbatim from the projection this replaces:
     * a scope that declares no `buildResult` absorbs the failure as `UNSTABLE`, and a
     * scope that declares no `stageResult` inherits whatever `buildResult` said. They are
     * now expressed over the closed [CatchErrorBuildResult] type instead of over a free
     * string that a runtime `else` read as `UNSTABLE` whatever it was.
     */
    private fun StepSpec.CatchError.toCoreWorkflowControlInput(): CoreWorkflowControlInput {
        val effectiveBuildResult = buildResult ?: CatchErrorBuildResult.Unstable
        return CoreWorkflowControlInput(
            fold = BodyOutcomeFold.CONTAINMENT,
            buildResult = effectiveBuildResult,
            stageResult = stageResult ?: effectiveBuildResult,
            message = message,
            // The DSL exposes no interruption flag for `catchError`; the family declares
            // that it contains them, exactly as the projection it replaces did.
            catchInterruptions = true,
        )
    }

    /**
     * The same transformation for `warnError`, whose two results are FIXED by the family:
     * a warning scope absorbs the failure as `UNSTABLE` and reports the stage as
     * `UNSTABLE`. The author cannot say otherwise, so the compiler does not invent a
     * value for it either — it states the family's own.
     */
    private fun StepSpec.WarnError.toCoreWorkflowControlInput(): CoreWorkflowControlInput =
        CoreWorkflowControlInput(
            fold = BodyOutcomeFold.OUTPUT_DECORATION,
            buildResult = CatchErrorBuildResult.Unstable,
            stageResult = CatchErrorBuildResult.Unstable,
            message = message,
            catchInterruptions = catchInterruptions,
        )

    /**
     * The compiler knows the `StepSpec.Input -> CoreInputInput`
     * transformation, which is a DOMAIN decision; it does not know the wire
     * format, which is an ENCODING decision owned by [CoreInputWireCodec]. Pure,
     * total, one direction, and it does NOT resolve a blank message here: that
     * rule belongs to `inputIntentOf`, applied once at the Step.
*/
    private fun StepSpec.Input.toCoreInputInput(): CoreInputInput = CoreInputInput(
        message = message,
        ok = ok,
        submitter = submitter,
        id = id,
        timeoutSeconds = timeoutSeconds,
    )

    /**
     * The compiler knows the `StepSpec.Lock -> CoreLockInput`
     * transformation, which is a DOMAIN decision (what the step takes as
     * input); it does not know the wire format, which is an ENCODING decision
     * owned by [CoreLockWireCodec]. Pure, total, one direction, no defaults
     * invented here: every field maps verbatim.
*/
    private fun StepSpec.Lock.toCoreLockInput(): CoreLockInput = CoreLockInput(
        resource = resource,
        timeoutSeconds = timeoutSeconds,
        reason = reason,
        skipIfLocked = skipIfLocked,
    )

    /**
     * The compiler knows the `StepSpec.WaitUntilBlock ->
     * CoreWaitUntilInput` transformation, which is a DOMAIN decision (what the
     * block declares); it does not know the wire format, which is an ENCODING
     * decision owned by [CoreWaitUntilWireCodec]. Pure, total, one direction, no
     * defaults invented here: every field maps verbatim.
*/
    private fun StepSpec.WaitUntilBlock.toCoreWaitUntilInput(): CoreWaitUntilInput = CoreWaitUntilInput(
        initialRecurrencePeriod = initialRecurrencePeriod,
        maxBackoffMs = maxBackoffMs,
    )
}
