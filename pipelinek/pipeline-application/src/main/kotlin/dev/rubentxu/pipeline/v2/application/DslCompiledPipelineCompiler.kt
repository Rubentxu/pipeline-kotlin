package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.DefinitionIdentityInput
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.DeterministicIdGenerator
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.StageOption
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.PostSpec
import dev.rubentxu.pipeline.v2.domain.StageBody
import dev.rubentxu.pipeline.v2.domain.StageId
import dev.rubentxu.pipeline.v2.domain.StageNode
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepNode
import dev.rubentxu.pipeline.v2.domain.SourceDescriptor
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.dsl.PipelineSpec
import dev.rubentxu.pipeline.v2.dsl.StepSpec
import dev.rubentxu.pipeline.v2.sdk.scm.git.step.ScmGitCheckoutKey

/**
 * Transitional application adapter from the current DSL aggregate to the
 * canonical executable IR. It deliberately bypasses PipelineDefinition and
 * SpecDefinitionMapper; validator/planner migration is
 * StepSpec.WriteFile is re-mapped to `core.file.writeFile` with typed payload.
 * The checkout lowers to the SCM/Git plugin's own step (`scm-git.checkout`):
 * the plugin owns that key and the wire format of its input, and this compiler
 * projects the domain's SCM carrier onto the plugin's codec instead of writing
 * the payload itself. The compiler therefore never invents a key for a step it
 * does not implement — it asks the step's owner for the one it registered.
 * Body-aware steps:
 * - catchError / warnError: compiled to [BlockStepNode] with canonical Body-execution IR.
 *   The scope's contract travels in the block payload (`CoreWorkflowControlWireCodec`) and
 *   its children travel in the block BODY, so the scope is executed by the canonical
 *   engine and NOT translated into a shell script.
 * - timeout / retry / dir / withCredentials: compiled to [BlockStepNode] with canonical
 * Body-execution IR (substrate)
 * Unstable: compiled via `DslTerminalFamilyTranslator.rewriteUnstable` to the legacy linear sequence.
*/
object DslCompiledPipelineCompiler {

    private const val COMPILER_VERSION = "dsl-compiler-v1"

    /**
     * The parent token the pipeline's `post` steps mint their identities into.
     *
     * It carries the CONDITION NAME, and the condition names are UPPERCASE
     * while every stage token is lowercased by [stableToken]. So no stage —
     * whatever its name — can mint the identity of a pipeline's finalizer: a
     * stage's body step is `<lowercased stage token>/<step>-<n>` and a stage's
     * finalizer is `<lowercased stage token>/post-<CONDITION>/<step>-<n>`, and
     * neither of them can be this one.
     */
    private const val PIPELINE_POST_TOKEN_PREFIX = "pipeline-post"

    fun compile(
        spec: PipelineSpec,
        sourcePath: String,
        sourceContent: String,
        pluginLockDigest: Digest,
    ): CompiledPipeline {
        require(sourcePath.isNotBlank()) { "sourcePath must not be blank" }
        val definitionId = DeterministicIdGenerator.definitionId(
            DefinitionIdentityInput(
                source = sourceContent,
                compatibilityVersion = COMPILER_VERSION,
                semanticInputs = mapOf("pluginLockDigest" to pluginLockDigest.value),
            ),
        )
        // The pipeline's stage scope: sibling stages mint their identity into the
        // pipeline root, so two of them that normalize to the same token would share
        // one StageId. The scope is where that collision is caught.
        val stageScope = IdentityScope("the pipeline's stage scope")
        val stages = spec.stages.map { stageNode(it, stageScope) }

        return CompiledPipeline(
            id = definitionId,
            source = SourceDescriptor(sourcePath, Digest(sha256(sourceContent))),
            parameters = spec.parameters,
            form = spec.form,
            stages = stages,
            // The variables the pipeline declares are the pipeline's own. The
            // stages carry them as their default, but the parts of the run that
            // belong to no stage — the pipeline's `post` — run with them too, so
            // the declaration is carried here as well.
            environment = spec.environment?.let { EnvironmentSpec(it) } ?: EnvironmentSpec.empty(),
            // The pipeline's `post` block becomes typed IR data, exactly as a
            // stage's does. The COMPILER only projects; it never decides which
            // finalizer runs — that is the pure PostPlanner's job at execution
            // time, and it is the same job for the pipeline's close.
            post = spec.post.conditions
                .takeIf { it.isNotEmpty() }
                ?.let { declared ->
                    PostSpec(
                        conditions = declared.mapValues { (condition, steps) ->
                            stepNodes(steps, "$PIPELINE_POST_TOKEN_PREFIX-${condition.name}")
                        },
                    )
                },
            pluginLockDigest = pluginLockDigest,
        )
    }

    private fun stageNode(
        stage: dev.rubentxu.pipeline.v2.dsl.StageSpec,
        stageScope: IdentityScope,
    ): StageNode {
        val stageToken = stageScope.tokenFor(stage.name)
        val stageId = StageId(stageToken)
        val body = when {
            stage.steps.size == 1 && stage.steps.single() is StepSpec.Parallel -> {
                val parallel = stage.steps.single() as StepSpec.Parallel
                // Sibling branches mint their identity into the same parallel body,
                // so they share one scope.
                val branchScope = IdentityScope("stage '$stageToken' parallel branch scope")
                StageBody.Parallel(
                    parallel.branches.map { branch ->
                        val branchToken = "$stageToken/branch-${branchScope.tokenFor(branch.name)}"
                        StageNode(
                            id = StageId(branchToken),
                            name = branch.name,
                            body = StageBody.Steps(
                                stepNodes(branch.steps, branchToken),
                            ),
                        )
                    },
                )
            }
            stage.steps.any { it is StepSpec.Parallel } ->
                error("Stage '${stage.name}' cannot mix a parallel body with sibling steps")
            else -> StageBody.Steps(
                stepNodes(stage.steps, stageToken),
            )
        }

        return StageNode(
            id = stageId,
            name = stage.name,
            environment = stage.environment?.let(::EnvironmentSpec) ?: EnvironmentSpec.empty(),
            options = stage.options.toOptions(),
            body = body,
            directives = stage.directives,
            // The declared `post` block becomes typed IR data. The
            // COMPILER only projects; it never decides which finalizer runs —
            // that is the pure PostPlanner's job at execution time.
            post = stage.post.conditions
                .takeIf { it.isNotEmpty() }
                ?.let { declared ->
                    PostSpec(
                        conditions = declared.mapValues { (condition, steps) ->
                            stepNodes(steps, "$stageToken/post-${condition.name}")
                        },
                    )
                },
        )
    }

    /**
     * Linearizes a list of step specs into a flat list of canonical step nodes.
     * Every body-bearing family — catchError/warnError included — lowers through
     * [BlockStepNode] (body-execution IR), so a scope's children keep their own durable
     * rows instead of becoming text inside an invented shell script.
     * Terminal steps → [OpaqueStepNode].
*/
    private fun stepNodes(steps: List<StepSpec>, parentToken: String): List<StepNode> {
        val occurrences = mutableMapOf<String, Int>()
        // Sibling steps mint their identity into the same parent token, so they share
        // one scope.
        val scope = IdentityScope("the body of '$parentToken'")
        // The identities of the WHOLE sibling set are minted BEFORE any of them is
        // compiled.
        //
        // ## WHY THE SET IS MINTED FIRST
        //
        // A name collision is a fact about the SET: two siblings that normalize to the
        // same token would mint the SAME StepId, and the durable journal records that
        // identity as the step's own name. The set is complete before the first payload
        // is encoded, so the refusal about the set can arrive first -- and it is the
        // refusal that names BOTH names.
        //
        // A shape with no canonical payload is a fact about ONE member of the set, and
        // it is refused after. The order is deliberate and it is part of the contract:
        // the compiler refuses the set before it refuses a member of it.
        steps.forEach { scope.tokenFor(it.identityName) }
        return steps.flatMap { step ->
            // The counter follows the INNER name (see [identityName]): two named `sh` steps
            // are `sh-0` and `sh-1`. The name is what tells siblings apart.
            val identity = step.identityName
            val occurrence = occurrences[identity] ?: 0
            occurrences[identity] = occurrence + 1
            stepNode(step, parentToken, occurrence, scope)
        }
    }

    /**
     * The name that tells two siblings apart.
     *
     * A [StepSpec.Slot] is sugar: the step it names is the one that gets an identity, so
     * the occurrence counter follows the INNER name and not the wrapper's. Two named `sh`
     * steps are then `sh-0` and `sh-1`, exactly like two unnamed ones — and the name that
     * tells them apart is carried by the node, not by its position in a string.
     */
    private val StepSpec.identityName: String
        get() = when (this) {
            is StepSpec.Slot -> step.identityName
            else -> name
        }

    /**
     * Lowers a named slot. The step the slot NAMES is the step that runs, and the
     * name is the ADDRESS the plugin will use to reach it later.
     *
     * The name is independent of the kind: two steps of the same kind can live in one
     * body as long as the plugin named them apart.
     */
    private fun slotNode(
        step: StepSpec.Slot,
        parentToken: String,
        occurrence: Int,
        scope: IdentityScope,
    ): List<StepNode> {
        if (step.step is StepSpec.Slot) {
            error("A slot cannot name another slot: '${step.slotName}'")
        }
        val named = stepNode(step.step, parentToken, occurrence, scope)
        if (named.size != 1) {
            error(
                "A slot names exactly one step: '${step.slotName}' lowered to " +
                    "${named.size} steps",
            )
        }
        return listOf(named.single().withSlot(PluginStepId(step.slotName)))
    }

    /**
     * Converts one StepSpec into one or more canonical StepNode IR nodes.
     * Body-aware steps → BlockStepNode; terminal steps → OpaqueStepNode.
*/
    private fun stepNode(
        step: StepSpec,
        parentToken: String,
        occurrence: Int,
        scope: IdentityScope,
    ): List<StepNode> {
        return when (step) {
            // Carries the plugin StepKey + already
            // encoded input verbatim. The compiler NEVER knows a concrete external StepKey, never
            // resolves a StepDefinition, never decodes/re-encodes the typed input. Runtime
            // registry/preparation resolves it. Lowering to StructuralRegistry is the SAME family as
            // core.echo / core.sh.
            is StepSpec.RegistryStepSpec -> listOf(
                OpaqueStepNode(
                    id = StepId("$parentToken/${scope.tokenFor(step.name)}-$occurrence"),
                    pluginStepId = step.stepKey,
                    payload = VersionedStepPayload(
                        step.schemaVersion,
                        step.encodedInput.value,
                    ),
                ),
            )
            // Generic open-registry Block lowering. The plugin StepKey is carried
            // verbatim into a BlockStepNode; the canonical body children are compiled
            // recursively (the SAME lowering every core Block Step uses). Runtime admission
            // resolves the declared BodyExecutionPolicy from the open registry and rejects
            // fail-closed BEFORE any child runs. The compiler never knows a concrete key.
            is StepSpec.RegistryBlockSpec -> {
                val token = scope.tokenFor(step.name)
                listOf(
                    BlockStepNode(
                        id = StepId("$parentToken/$token-body-$occurrence"),
                        pluginStepId = step.stepKey,
                        payload = VersionedStepPayload(
                            step.schemaVersion,
                            step.encodedInput.value,
                        ),
                        body = stepNodes(step.body, "$parentToken/$token-body-$occurrence"),
                    ),
                )
            }
            is StepSpec.Slot -> slotNode(step, parentToken, occurrence, scope)
            is StepSpec.WriteFile -> listOf(
                DslTerminalFamilyTranslator.writeFileNode(step, "$parentToken/${scope.tokenFor(step.name)}-$occurrence"),
            )
            // A control scope is a body-bearing step, exactly like `dir` or `retry`.
            // It used to be rewritten into a linear sequence of shell segments; now it
            // lowers through the SAME block machinery every other body family uses, and
            // its contract travels in the block payload.
            is StepSpec.CatchError,
            is StepSpec.WarnError,
            is StepSpec.TimeoutBlock,
            is StepSpec.RetryBlock,
            is StepSpec.Dir,
            is StepSpec.WithCredentialsBlock,
            is StepSpec.Timestamps,
            is StepSpec.WithEnv,
            is StepSpec.WithTools,
            is StepSpec.WithEnvironment -> blockStepNode(
                step = step,
                parentToken = parentToken,
                occurrence = occurrence,
                scope = scope,
            )
            // WaitUntil projects to canonical BlockStepNode (body-owning).
            // The else -> OpaqueStepNode catch-all MUST NOT fire for this key.
            is StepSpec.WaitUntilBlock -> blockStepNode(
                step = step,
                parentToken = parentToken,
                occurrence = occurrence,
                scope = scope,
            )
            // Core.lock lowers through the SAME block machinery; the
            // Wire payload is produced exclusively by CoreLockWireCodec
            // The else -> OpaqueStepNode catch-all MUST NOT fire for this key.
            is StepSpec.Lock -> blockStepNode(
                step = step,
                parentToken = parentToken,
                occurrence = occurrence,
                scope = scope,
            )
            // Core.input lowers through the SAME block machinery; the
            // Wire payload is produced exclusively by CoreInputWireCodec
            // The else -> OpaqueStepNode catch-all MUST NOT fire for this key.
            is StepSpec.Input -> blockStepNode(
                step = step,
                parentToken = parentToken,
                occurrence = occurrence,
                scope = scope,
            )
            // `unstable` mints a FIXED token ('unstable'), not one derived from an
            // author-controlled name, so it has no scope to mint into.
            is StepSpec.Unstable -> DslTerminalFamilyTranslator.rewriteUnstable(
                message = step.message,
                parentToken = parentToken,
                occurrence = occurrence,
            )
            // StepSpec.Milestone has NO branch here, on purpose. The DSL
            // `milestone(ordinal, label)` lowers directly to StepSpec.RegistryStepSpec
            // (the open-world registry path), so the legacy shape carries no canonical
            // payload of its own and the generic arm refuses it.
            // The checkout is NOT a core Step: the SCM/Git plugin IMPLEMENTS it, under
            // the key `scm-git.checkout`, and the plugin owns that key AND the wire
            // format of its input. The core DSL's surface (`git(..)`, `checkout(..)`)
            // is what lowers to it, so the compiler names the key the step is
            // REGISTERED under — the one `RegistryStepMetadataResolver` can resolve —
            // instead of minting a `core.checkout` that no registry has ever contained.
            //
            // The old shape had two defects and they were the same defect seen twice:
            // the key it minted belonged to no step, and the payload it wrote by hand
            // was a second version of a format the plugin's codec already owned. A
            // checkout built by the core DSL compiled to a step that could not run.
            //
            // This branch is NOT a dispatch mechanism for plugin steps: a NEW official
            // step still arrives through `registryStep` (the plugin's own façade) and
            // needs no case here. What lowers here is the CORE's own surface.
            is StepSpec.Checkout -> listOf(
                OpaqueStepNode(
                    id = StepId("$parentToken/${scope.tokenFor(step.name)}-$occurrence"),
                    pluginStepId = ScmGitCheckoutKey.VALUE,
                    payload = VersionedStepPayload(PAYLOAD_SCHEMA_VERSION, DslTerminalFamilyTranslator.checkoutPayload(step.scm)),
                ),
            )
            else -> DslTerminalFamilyTranslator.opaqueNode(step, parentToken, occurrence, scope)
        }
    }

    private fun blockStepNode(
        step: StepSpec,
        parentToken: String,
        occurrence: Int,
        scope: IdentityScope,
    ): List<StepNode> = DslBlockFamilyTranslator.translate(step, parentToken, occurrence, scope, ::stepNodes)

    /**
     * The same node, addressed by [slot].
     *
     * The name travels with the node because that is where the engine reads it: the node
     * IS the step, and the slot is one of its attributes.
     */
    private fun StepNode.withSlot(slot: PluginStepId): StepNode = when (this) {
        is OpaqueStepNode -> copy(slot = slot)
        is BlockStepNode -> copy(slot = slot)
    }

    // Stage options surface carries ONLY timeout (the only option
    // with a runtime interpreter, projected via projectShellOptions). retry/skip were
    // removed from the DSL surface; unrepresentable instead of accepted-and-dropped.
    // The typed value now goes straight into the [StageOption] ADT. It used
    // to be flattened to `OptionSpec("timeout", it.toString())` and recovered by
    // the interpreter with a name filter plus `toLongOrNull`, which made the
    // carrier survive only as text. A non-positive value is rejected by the
    // ADT's own invariant rather than becoming a stage that fails at run time.
    // The KDoc here used to say this conversion was total. It was not:
    // `OptionsSpec` had no validation, so `Math.multiplyExact` was a live
    // `ArithmeticException` reachable from `OptionsSpec(timeout = Long.MAX_VALUE)`
    // and from `options { timeout(Long.MAX_VALUE) }`. Both doors now consult one
    // shared bound (`StageTimeout`, inside the DSL module), so the seconds reaching
    // this function are already in `1..Long.MAX_VALUE / 1_000` and the multiply
    // cannot overflow. `multiplyExact` is therefore KEPT: it is now an assertion
    // that the boundary holds rather than a crash site, and deleting it would
    // remove the check that would catch a future door opened without the bound.
    private fun dev.rubentxu.pipeline.v2.dsl.OptionsSpec?.toOptions(): List<StageOption> {
        if (this == null) return emptyList()
        return buildList {
            timeout?.let { add(StageOption.Timeout(Math.multiplyExact(it, 1_000L))) }
        }
    }

    /** Shared utility. Same bytes, same lowercase hex as the previous local helper */
    private fun sha256(value: String): String = Sha256.ofText(value)
}
