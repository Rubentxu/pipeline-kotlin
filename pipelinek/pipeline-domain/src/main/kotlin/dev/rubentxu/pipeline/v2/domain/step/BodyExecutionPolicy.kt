package dev.rubentxu.pipeline.v2.domain.step

import dev.rubentxu.pipeline.v2.domain.BodyInvocationPolicy
import dev.rubentxu.pipeline.v2.domain.ContextKind
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.StepBody
import dev.rubentxu.pipeline.v2.domain.StepDescriptor
import kotlinx.serialization.Serializable

/**
 * What the engine does with the TYPED OUTCOME a body produced.
 *
 * ## Why this exists
 *
 * A control scope (`catchError`/`warnError`) does not reshape execution: the body
 * still runs once, in the caller's own context. What it does is FOLD the body's
 * outcome — absorb it, or turn it into an output decoration. That fold used to be
 * owned by a compiler-side projection into a shell script, which is why the product
 * carried two execution authorities; the fold itself is a domain decision and lives
 * here, declared on the descriptor, so the canonical engine can implement it without
 * branching on a StepKey.
 *
 * ## The two folds
 *
 * - [CONTAINMENT]: the body's failure is absorbed and the scope's outcome is the
 *   DECLARED one (`Success`/`Unstable`/`Failure`). This is `catchError`.
 * - [OUTPUT_DECORATION]: the scope always ends UNSTABLE and publishes a warning.
 *   This is `warnError`.
 *
 * The fold is a property of the Step KIND, never of one invocation: the same
 * declared fold applies to every run of that family.
 */
enum class BodyOutcomeFold {

    /**
     * The body's failure is absorbed by the scope, whose outcome becomes the
     * DECLARED one instead of the body's.
     */
    CONTAINMENT,

    /**
     * The scope always ends UNSTABLE and publishes a warning about what it saw.
     */
    OUTPUT_DECORATION;

    /**
     * The [ContextKind] a descriptor MUST declare to host this fold.
     *
     * The two folds own the two context kinds that the legacy projection
     * implemented as shell side effects, and that had no consumer until this fold:
     * containment is the cancellation of a failure, and decoration is a decoration
     * of the output.
     */
    val requiredContextKind: ContextKind
        get() = when (this) {
            CONTAINMENT -> ContextKind.CANCELLATION
            OUTPUT_DECORATION -> ContextKind.OUTPUT_DECORATOR
        }
}

/**
 * Static, pre-decode declaration of HOW the body of a block Step is executed
 * ## Why this exists
 * The engine must decide the execution shape of a body (run it once in sequence,
 * project a scope around it, retry it, fan it out) BEFORE typed input decode, and
 * it must do so WITHOUT branching on a concrete StepKey. Today that decision is
 * taken by name (`when (pluginStepId.value) { "core.dir" -> ... }`), which is the
 * concreteness debt this policy exists to remove.
 * The policy is the typed replacement: it is DECLARED on the
 * [StepDescriptor] of the Step family (criterion 2), RESOLVED by a pure function
 * over the open [StepRegistry] (criterion 3), and REJECTED fail-closed when the
 * declaration is unknown, incoherent, or not executable by the engine (criterion 4).
 * ## What it is NOT
 * - NOT runtime data. `dir`'s path, `withEnv`'s overrides, `timeout`'s seconds and
 *   `retry`'s `maxAttempts` are decoded typed input, never part of the policy.
 *   The policy is a total function of the Step KIND, identical on every run.
 * - NOT a replacement for [BodyInvocationContext] / [ExecutionContextPatch], which
 *   carry the runtime VALUES projected around one invocation.
 * - NOT a step-name carrier. `BodyExecutionPolicy` names shapes of execution; a
 *   Step family declares which shape it has. The engine reads the shape, not the key.
 * ## Relationship to the existing descriptor metadata
 * [dev.rubentxu.pipeline.v2.domain.StepBody.Declared.invocation] (cardinality) and
 * [dev.rubentxu.pipeline.v2.domain.StepBody.Declared.introduces] (context-kind hint) CANNOT
 * derive the execution shape: `core.timeout` declares `Scoped(Deadline)` and
 * `core.catchError` declares `Folding(CONTAINMENT)`, and both declare
 * [ContextKind.CANCELLATION]. The policy is therefore declared
 * explicitly and checked for COHERENCE against those hints
 * ([BodyPolicyRejection.IncoherentMetadata]) rather than derived from them.
*/
@Serializable
sealed interface BodyExecutionPolicy {

    /**
     * The body runs once, in declaration order, in the caller's own execution
     * context. No projection, no repetition, no fan-out, no fold: the body's
     * outcome IS the scope's outcome.
*/
    data object Sequential : BodyExecutionPolicy

    /**
     * The body runs once, in the caller's own execution context, and its typed
     * outcome is FOLDED by the engine according to [fold].
     *
     * The fold is NOT an execution reshape: the body runs exactly once, in the
     * caller's context, exactly as under [Sequential]. What the fold changes is
     * what the engine does with the outcome the body produced — absorb it
     * ([BodyOutcomeFold.CONTAINMENT]) or turn it into an output decoration
     * ([BodyOutcomeFold.OUTPUT_DECORATION]).
     *
     * The fold is declared here rather than derived from a StepKey on purpose:
     * the whole point of this policy is that the engine reads a DECLARATION
     * instead of branching on a name, and a fold that lived outside the policy
     * would be exactly such a branch.
*/
    data class Folding(val fold: BodyOutcomeFold) : BodyExecutionPolicy

    /**
     * The body runs once inside a single derived execution context projected from
     * the Step's typed input (a working directory, an environment overlay, a
     * deadline, a credential lease, a timestamp source).
     * The projection is pure derivation: the parent context is never mutated
     * (law). The runtime VALUE of the projection arrives through the typed
     * input and reaches the engine as an [ExecutionContextPatch].
*/
    data class Scoped(val projection: BodyContextProjection) : BodyExecutionPolicy

    /**
     * The body is re-dispatched until its typed outcome is no longer a retryable
     * failure or the decoded attempt budget is exhausted.
     * Each attempt carries a deterministic per-attempt identity so restart and
     * replay reconstruct attempt state from durable control rows and the journal,
     * Never from memory
     * The optional [waitUntil] sub-shape carries `waitUntil`-specific timing
     * parameters (initial recurrence, poll backoff ceiling) and is consumed by the canonical
     * body engine without a per-StepKey branch. When `null`, the body is a
     * plain retry of the declared [policy]; when set, the engine re-dispatches
     * with the declared poll cadence and emits `WaitUntilPolled` / `WaitUntilCompleted`
     * events. The shape remains `RETRYING` — a `waitUntil` body is a
     * repeating body, never a brand-new shape.
*/
    data class Retrying(
        val policy: RetryPolicy,
        val waitUntil: WaitUntilShape? = null,
    ) : BodyExecutionPolicy

    /**
     * The body's branches are dispatched concurrently and their typed outcomes
     * folded by the declared branch policy. Branches are Named Bodies, not a
     * permanent stage-terminal.
*/
    data class Parallel(val policy: ParallelPolicy) : BodyExecutionPolicy

    /**
     * The closed family this policy belongs to, used for engine capability
     * admission ([BodyExecutionSupport]) without naming any Step.
*/
    val shape: BodyExecutionPolicyShape
        get() = when (this) {
            is Sequential -> BodyExecutionPolicyShape.SEQUENTIAL
            is Folding -> BodyExecutionPolicyShape.FOLDING
            is Scoped -> BodyExecutionPolicyShape.SCOPED
            is Retrying -> BodyExecutionPolicyShape.RETRYING
            is Parallel -> BodyExecutionPolicyShape.PARALLEL
        }

    /**
     * The policy a Step family declares when it does not reshape execution.
     *
     * The default runs the body once, in the caller's own context, and
     * leaves its outcome as the scope's outcome. A body declaration carries
     * its policy explicitly, so no descriptor receives this shape by
     * omission.
     */
    companion object {
        /** The body-less/sequential default: a Step that does not reshape execution. */
        val DEFAULT: BodyExecutionPolicy = Sequential
    }
}

/**
 * Closed family of [BodyExecutionPolicy]. Exhaustive over the ADT by construction:
 * adding a policy case forces every `when` over this enum and over
 * [BodyExecutionPolicy] to be revisited.
*/
enum class BodyExecutionPolicyShape {
    SEQUENTIAL,
    FOLDING,
    SCOPED,
    RETRYING,
    PARALLEL,
}

/**
 * Which engine executes a Step's body
 * ## Why this is a declaration and not a shape
 * [BodyExecutionPolicy] says WHAT shape the body has. It deliberately cannot say
 * WHO executes it, and the two do not agree today:
 * ```text
 * core.catchError   Folding(CONTAINMENT) -> canonical durable body engine
 * core.dir          Scoped(CWD)          -> canonical durable body engine
 * core.withEnv      Scoped(ENV)          -> canonical durable body engine
 * ```

 * `Sequential` is not the discriminator, because the canonical engine can run a
 * plain sequential body too. What differs is the FOLD: the containment of a
 * failing body and the output decoration are executed by the canonical engine as
 * a declared [BodyExecutionPolicy.Folding], not by a compiler-side projection.
 * This enum is therefore the declared migration frontier of body execution: the
 * canonical eligible body set is derived from it (never from a hard-coded list of
 * StepKeys), and `LEGACY_LINEAR` counts what is left to migrate.
 * ## Relationship to the routing axis
 * Different axis, deliberately not merged. Routing says HOW A STEP IS RESOLVED:
 * every Step goes through the open registry, and there is no second decode or
 * dispatch family. This enum classifies BODY EXECUTION ownership. A Step can be
 * resolved by the registry and still have its body owned by the canonical body
 * engine (`core.dir`), so neither axis can be derived from the other without a
 * false equivalence.
*/
enum class BodyExecutionOwner {

    /**
     * The body is re-entered and executed by the canonical durable body engine:
     * scope projection, attempt re-dispatch, and typed event emission all live
     * there. It is the target state for every body, and since it is also
     * REQUIRED to be stated: a body row that omits its owner does not compile, so
     * no Step acquires canonical semantics by defaulting.
*/
    CANONICAL_ENGINE,

    /**
     * The body's semantics are still implemented by the legacy linear
     * workflow-control rewrite. A Step declaring this is NOT eligible for the
     * canonical durable runner and must be rejected there before any effect,
     * never executed as an empty shell.
     *
     * No core body declares this owner today: the control scopes that used to
     * declare it now declare a [BodyExecutionPolicy.Folding] and are executed by
     * the canonical engine. The case stays published because it is the declared
     * frontier — a body whose semantics no engine implements yet still has to be
     * able to say so, and it is refused rather than executed as an empty shell.
*/
    LEGACY_LINEAR,

    /**
     * The handler owns the INVOCATION decision; the engine still owns EXECUTION
     * A Step declaring this runs its registered handler through the canonical
     * durable spine, and reaches its own body only through a
     * [BodyContinuation] the engine binds for that invocation. The engine NEVER
     * auto-executes the children of such a Step: if the handler does not invoke
     * the continuation, the body does not run, and that is the declared
     * semantics, not a missing effect.
     * ## Invocation authority is not execution authority
     * This owner is about WHEN, WHETHER and HOW MANY TIMES the body is invoked —
     * a decision that belongs to the Step author, because a wrapper, a retry
     * condition or a plugin-specific rule is not expressible by the engine. It
     * is NOT about who executes the children. The engine remains the only
     * executor, through the same durable body loop, with the same journal,
     * events and replay law as any other body.
     * The handler never receives a [dev.rubentxu.pipeline.v2.domain.StepNode], never iterates children and never
     * executes a body itself. It receives a bound continuation and nothing else.
*/
    HANDLER_CONTINUATION,
}

/**
 * Which single context dimension a [BodyExecutionPolicy.Scoped] body projects.
 * Closed ADT, 1:1 with the scope kinds the engine can derive. It names the
 * DIMENSION, never the Step: no case carries a StepKey.
*/
@Serializable
sealed interface BodyContextProjection {

    /** Runs the body with the working directory projected from decoded input (`dir`). */
    data object WorkingDirectory : BodyContextProjection

    /** Runs the body with an environment overlay projected from decoded input (`withEnv`). */
    data object Environment : BodyContextProjection

    /** Runs the body under a relative-timestamp source (`timestamps`). */
    data object Timestamps : BodyContextProjection

    /** Runs the body under a deadline projected from decoded input (`timeout`). */
    data object Deadline : BodyContextProjection

    /** Runs the body with a bound credential lease (`withCredentials`). */
    data object CredentialLease : BodyContextProjection

    /**
     * Runs the body with tool requirements activated around it (`withTools`).
     *
     * The requirements arrive as decoded input; the activation itself is
     * acquired when the body starts, because only then is a machine there
     * to answer for what is installed on it.
     */
    data object ToolActivation : BodyContextProjection

    /**
     * Runs the body with a reusable environment activated around it.
     *
     * The reference arrives as decoded input; the definition it names is
     * resolved and the tools and credentials it declares are acquired when
     * the body starts, because only then is a machine there to answer for
     * what is installed and stored on it.
     */
    data object EnvironmentActivation : BodyContextProjection

    /**
     * The [ContextKind] a descriptor MUST declare to host this projection, or
     * `null` when the dimension has no corresponding declared context kind.
     * [Timestamps] has none: the existing [ContextKind] family enumerates
     * ENVIRONMENT / CWD / CREDENTIALS / OUTPUT_DECORATOR / CANCELLATION, and a
     * timestamp source is none of those. The `null` is a real "no corresponding
     * kind" fact of the closed [ContextKind] family, not a sentinel.
*/
    val requiredContextKind: ContextKind?
        get() = when (this) {
            is WorkingDirectory -> ContextKind.CWD
            is Environment -> ContextKind.ENVIRONMENT
            is CredentialLease -> ContextKind.CREDENTIALS
            is Deadline -> ContextKind.CANCELLATION
            is ToolActivation -> ContextKind.TOOLS
            is EnvironmentActivation -> ContextKind.ENVIRONMENT_ACTIVATION
            is Timestamps -> null
        }
}

/**
 * Structural retry parameters that are a property of the Step KIND (not of one
 * invocation): the key from which each attempt's deterministic body-path segment
 * is derived. Attempt COUNT is decoded typed input and is deliberately absent.
*/
@Serializable
data class RetryPolicy(
    /** Segment key for per-attempt identity; mirrors [AttemptSegment]'s default. */
    val attemptKey: PluginStepId = PluginStepId("retry-attempt"),
)

/**
 * `waitUntil`-specific sub-shape carried by [BodyExecutionPolicy.Retrying.waitUntil].
 * Declared on the Step descriptor (not derived from a StepKey) so the canonical
 * body engine can dispatch the polling loop without a per-StepKey branch in the
 * coordinator. The default `initialRecurrencePeriodMs` matches Jenkins verbatim
 * (`1000ms`). Jenkins' `quiet` flag is deliberately absent: this engine renders the polling
 * narration at `Family.NOTE`, which `ObservationView.NORMAL` already hides, so the flag had
 * no observable effect to carry and carrying it would be a metadata field nothing reads.
 * The shape is a structural property of the Step KIND, not runtime data: the
 * engine re-dispatches the body using this declaration; the attempt budget and
 * the deadline still arrive as decoded typed input.
*/
@Serializable
data class WaitUntilShape(
    val initialRecurrencePeriodMs: Long = DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS,
    val maxBackoffMs: Long = DEFAULT_WAIT_UNTIL_MAX_BACKOFF_MS,
)

/**
 * The poll cadence a `waitUntil` uses when neither the call site nor its payload declares one.
 * One authority, declared here because this is the innermost module every participant can
 * reach: the DSL surface (`StepSpec`, `StageScope`), the block carrier, both codecs and the
 * descriptor all name it instead of writing a value. `1000ms` is Jenkins' own `waitUntil`
 * interval and is what this engine executed before the parameter became readable, so naming
 * it preserves every pipeline that omits the argument.
 * Before it was named, six sites declared a value — three `1000L` and three `1L` — and each
 * was dead for a different reason, so the disagreement was invisible rather than harmless.
*/
const val DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS: Long = 1_000L

/**
 * The backoff ceiling a `waitUntil` polls with when neither the call site nor its payload
 * declares one.
 * The second half of the waitUntil default authority, beside
 * [DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS]. It lives in the domain rather than in the
 * wire codec because the DSL surface needs it too: once `StageScope.waitUntil` exposes the
 * ceiling, `StepSpec` and `StageScope` must default to the same value, and an `internal`
 * constant in `pipeline-application` cannot be named from `pipeline-scripting-api`. A second
 * literal on the DSL side would be a second authority for the same question -- which is how
 * six sites ended up declaring three `1000L` and three `1L` for the cadence.
 * `60_000ms` is the value every polling branch used before the ceiling became readable.
*/
const val DEFAULT_WAIT_UNTIL_MAX_BACKOFF_MS: Long = 60_000L

/**
 * Structural parallel parameters that are a property of the Step KIND: the key
 * from which each branch's deterministic body-path segment is derived. Branch
 * COUNT and failure mode are decoded typed input and are deliberately absent.
*/
@Serializable
data class ParallelPolicy(
    /** Segment key for per-branch identity; mirrors [BodyRefs.branchBody]'s usage. */
    val branchKey: PluginStepId = PluginStepId("parallel-branch"),
)

/**
 * The execution shapes an engine build can actually execute.
 * Admission is over the CLOSED [BodyExecutionPolicyShape] family, never over a
 * StepKey: an engine that supports `SCOPED` supports every Step declaring a
 * `Scoped` policy, core or external, with no privileged path. A Step whose
 * declared shape is outside this set is rejected before any effect
 * ([BodyPolicyRejection.UnsupportedByEngine]).
*/
data class BodyExecutionSupport(val shapes: Set<BodyExecutionPolicyShape>) {

    fun supports(policy: BodyExecutionPolicy): Boolean = policy.shape in shapes

    /**
     * The engine capability sets this product ships.
     *
     * Each constant names the shapes one engine build admits, except `NONE`
     * and `FULL`, which are the representability extremes; the set the product
     * runs is the one that names every shape the canonical engine can execute.
     * A Step declaring a shape outside the set is rejected with
     * [BodyPolicyRejection.UnsupportedByEngine] rather than executed wrongly.
     */
    companion object {
        /** No body execution supported: every body-bearing Step is rejected. */
        val NONE: BodyExecutionSupport = BodyExecutionSupport(emptySet())

        /**
         * The engine support: the coordinator still executes bodies through its
         * concrete scope switch, so only `Sequential` bodies are policy-addressable.
*/
        val SEQUENTIAL_ONLY: BodyExecutionSupport =
            BodyExecutionSupport(setOf(BodyExecutionPolicyShape.SEQUENTIAL))

        /**
         * The engine support: the coordinator projects scoped bodies, re-dispatches
         * retrying bodies and runs plain sequential bodies, and it resolves all three
         * from the declared policy instead of from a StepKey switch.
         * `PARALLEL` is deliberately absent: branch fan-out is still executed as a plain
         * sequence, so a Step declaring `Parallel` is rejected fail-closed rather than
         * run sequentially and losing the fan-out.
         * `FOLDING` is deliberately absent too: an engine that does not implement the
         * fold must refuse a folding body rather than run it and drop the effect.
*/
        val SCOPED_SEQUENTIAL_RETRYING: BodyExecutionSupport =
            BodyExecutionSupport(
                setOf(
                    BodyExecutionPolicyShape.SEQUENTIAL,
                    BodyExecutionPolicyShape.SCOPED,
                    BodyExecutionPolicyShape.RETRYING,
                ),
            )

        /**
         * The engine support of the canonical durable body engine: everything
         * [SCOPED_SEQUENTIAL_RETRYING] admits, plus the fold of a body's typed
         * outcome.
         *
         * This is a SEPARATE constant rather than an addition to the one above
         * because that one is a published name whose own text enumerates the
         * shapes it admits: widening it would make the name say less than the
         * value does. The narrower constant stays published and truthful — it
         * describes an engine build that cannot fold.
        */
        val SCOPED_SEQUENTIAL_RETRYING_FOLDING: BodyExecutionSupport =
            BodyExecutionSupport(
                setOf(
                    BodyExecutionPolicyShape.SEQUENTIAL,
                    BodyExecutionPolicyShape.SCOPED,
                    BodyExecutionPolicyShape.RETRYING,
                    BodyExecutionPolicyShape.FOLDING,
                ),
            )

        /** Every shape the closed family can express (representability proofs). */
        val FULL: BodyExecutionSupport =
            BodyExecutionSupport(BodyExecutionPolicyShape.entries.toSet())
    }
}

/**
 * Why a declared body execution policy cannot be admitted.
 * Closed ADT with distinct semantics: an unknown Step, an incoherent declaration
 * (a programmer defect in the descriptor), and an engine that cannot execute the
 * declared shape (a build capability gap) are three different situations with
 * three different remedies, and are never collapsed into a boolean or a string.
*/
sealed interface BodyPolicyRejection {

    /** No descriptor is registered for [key]: the Step is unknown, fail closed. */
    data class UnknownStep(val key: PluginStepId) : BodyPolicyRejection

    /**
     * [key] is a terminal Step ([StepBody.None]): it has no body, so it has no body
     * execution policy to resolve. Asking for one is a caller error, reported instead of
     * answered with a default.
     * A terminal Step has nowhere to declare a policy, so the question has no answer
     * other than a refusal; the case exists because the question remains askable, and it
     * must stay askable fail-closed.
*/
    data class NotABodyStep(val key: PluginStepId) : BodyPolicyRejection

    /**
     * The declared policy contradicts other descriptor metadata: the execution
     * shape cannot hold the bodies the descriptor declares, or a projected scope
     * or a fold requires a context kind the descriptor does not declare. Fail
     * closed rather than silently honouring one of two contradictory
     * declarations.
*/
    data class IncoherentMetadata(
        val key: PluginStepId,
        val declared: BodyExecutionPolicy,
        val detail: String,
    ) : BodyPolicyRejection

    /**
     * The declaration is well formed, but this engine build cannot execute the
     * shape. A capability gap in the engine, not a defect in the Step.
*/
    data class UnsupportedByEngine(
        val key: PluginStepId,
        val declared: BodyExecutionPolicy,
        val support: BodyExecutionSupport,
    ) : BodyPolicyRejection

    /**
     * The declared [BodyExecutionOwner] and the declared capabilities contradict
     * each other: a [BodyExecutionOwner.HANDLER_CONTINUATION] Step that does not
     * declare [BODY_CONTINUATION_CAPABILITY] has no way to reach its own body, and
     * a Step that declares the capability under any other owner was handed a
     * continuation it must not drive. Both are rejected before any effect instead of
     * being papered over by the engine executing the body on the Step's behalf.
*/
    data class IncoherentCapabilities(
        val key: PluginStepId,
        val owner: BodyExecutionOwner,
        val detail: String,
    ) : BodyPolicyRejection
}

/**
 * Typed outcome of policy resolution — the `Either<BodyPolicyError, BodyExecutionPolicy>`
 * of the resolver, expressed as the project's closed result algebra.
 * Never a boolean coupled to a nullable policy: a resolved policy carries the
 * policy, a rejection carries the typed reason.
*/
sealed interface BodyPolicyResolution {

    /**
     * The policy was admitted: the Step declares a shape this engine can
     * execute, and [policy] is the declaration to run it with.
     *
     * The resolution carries no effect of its own: the body still runs under
     * the rules the declared policy names, and the engine decides how.
     */
    data class Resolved(val key: PluginStepId, val policy: BodyExecutionPolicy) : BodyPolicyResolution

    /**
     * The policy was refused: the Step keeps its identity and [reason] says
     * why no policy was resolved.
     *
     * A refusal is an answer, not a failure to answer: the caller receives a
     * typed cause instead of an exception, and no body runs.
     */
    data class Rejected(val key: PluginStepId, val reason: BodyPolicyRejection) : BodyPolicyResolution

    /** The policy when resolved, or `null`. For ergonomic call sites, not for control flow. */
    val policyOrNull: BodyExecutionPolicy? get() = (this as? Resolved)?.policy

    /** The rejection when rejected, or `null`. For ergonomic call sites, not for control flow. */
    val rejectionOrNull: BodyPolicyRejection? get() = (this as? Rejected)?.reason
}

/**
 * Pure resolution of a Step family's declared [BodyExecutionPolicy].
 * `(StepDefinition, BodyExecutionSupport) -> BodyPolicyResolution`: no I/O, no
 * clock, no registry mutation, no exception for expected operational outcomes.
 * The engine interprets the returned value; it does not decide by Step name.
*/
fun interface BodyPolicyResolver {

    /**
     * Resolves the policy for [key].
     * Implementations MUST fail closed: an unregistered key, an incoherent
     * declaration, or a shape this engine cannot execute all return a
     * [BodyPolicyResolution.Rejected], never a permissive default.
*/
    fun resolve(key: PluginStepId): BodyPolicyResolution
}

/**
 * The canonical pure resolution function.
 * [descriptor] is `null` when the Step is unknown, which is a rejection and never
 * a default. Everything else is a total function of the declaration plus the
 * engine's declared support.
*/
fun resolveBodyExecutionPolicy(
    key: PluginStepId,
    descriptor: StepDescriptor?,
    support: BodyExecutionSupport,
): BodyPolicyResolution {
    if (descriptor == null) {
        return BodyPolicyResolution.Rejected(key, BodyPolicyRejection.UnknownStep(key))
    }

    //: the declaration is one value. A terminal Step has no policy to resolve, so the
    // only fail-closed answer is a typed rejection; there is no "sequential default" for a
    // Step with no body, and no contradictory declaration left to detect here.
    val declaredBody = descriptor.body.declared
        ?: return BodyPolicyResolution.Rejected(key, BodyPolicyRejection.NotABodyStep(key))
    val declared = declaredBody.execution.policy

    incoherenceOf(declaredBody, declared)?.let { detail ->
        return BodyPolicyResolution.Rejected(
            key,
            BodyPolicyRejection.IncoherentMetadata(key, declared, detail),
        )
    }

    if (!support.supports(declared)) {
        return BodyPolicyResolution.Rejected(
            key,
            BodyPolicyRejection.UnsupportedByEngine(key, declared, support),
        )
    }

    return BodyPolicyResolution.Resolved(key, declared)
}

/**
 * Resolves from a registered [StepDefinition], reading the policy off its contract
 * descriptor. This is the port the engine uses: the authority is the open
 * [StepRegistry], so a core Step and an external plugin Step resolve identically.
 * This overload additionally checks COHERENCE between the declared
 * [BodyExecutionOwner] and the declared capabilities, because only the contract carries
 * Both. The descriptor-only overload below cannot see the capabilities and is
 * therefore used for static validation where that half of the contract is not available.
*/
fun resolveBodyExecutionPolicy(
    definition: StepDefinition<*, *>,
    support: BodyExecutionSupport,
): BodyPolicyResolution {
    val key = definition.contract.key
    val resolved = resolveBodyExecutionPolicy(key, definition.contract.descriptor, support)
    if (resolved is BodyPolicyResolution.Rejected) {
        return resolved
    }
    val owner = definition.contract.descriptor.body.declared?.execution?.owner
    val declaresContinuation = BODY_CONTINUATION_CAPABILITY in definition.contract.requiredCapabilities
    // Exhaustive over the CLOSED owner family: an `else` here would silently absorb the next
    // case, which is exactly the debt this `when` exists to close. `null` is its
    // own branch and means "this Step declares no body at all", so there is no owner to be
    // coherent with; the descriptor-only resolution above already reported it as
    // NotABodyStep before this check is reached.
    val coherent = when (owner) {
        BodyExecutionOwner.HANDLER_CONTINUATION -> declaresContinuation
        BodyExecutionOwner.CANONICAL_ENGINE -> !declaresContinuation
        BodyExecutionOwner.LEGACY_LINEAR -> !declaresContinuation
        null -> true
    }
    return if (coherent) {
        resolved
    } else {
        BodyPolicyResolution.Rejected(
            key,
            BodyPolicyRejection.IncoherentCapabilities(
                key = key,
                owner = owner ?: BodyExecutionOwner.CANONICAL_ENGINE,
                detail = if (declaresContinuation) {
                    "declares $BODY_CONTINUATION_CAPABILITY but owner is $owner; a bound " +
                        "continuation is only meaningful for HANDLER_CONTINUATION"
                } else {
                    "declares owner $owner but does not declare $BODY_CONTINUATION_CAPABILITY, " +
                        "so its handler has no way to reach its own body"
                },
            ),
        )
    }
}

/**
 * Resolves from a [StepDescriptor] alone. Used where a descriptor is available
 * without a registered handler (e.g. static validation, representability checks).
 * Same laws, same fail-closed behaviour.
*/
fun resolveBodyExecutionPolicy(
    descriptor: StepDescriptor,
    support: BodyExecutionSupport,
): BodyPolicyResolution =
    resolveBodyExecutionPolicy(PluginStepId(descriptor.stepId), descriptor, support)

/**
 * [BodyPolicyResolver] over the open [StepRegistry], the only policy authority.
 * Lookup is by structural StepKey against the registry — the SAME seam that
 * resolves handlers — so there is exactly one registration authority and no
 * parallel step-name table. A key that is registered but whose declaration is
 * incoherent or unsupported is rejected exactly as an unknown key is.
*/
class RegistryBodyPolicyResolver(
    private val registry: StepRegistry,
    private val support: BodyExecutionSupport,
) : BodyPolicyResolver {

    override fun resolve(key: PluginStepId): BodyPolicyResolution =
        resolveBodyExecutionPolicy(
            key = key,
            descriptor = registry.definition(key)?.contract?.descriptor,
            support = support,
        )
}

/**
 * Coherence of a declared policy against the descriptor metadata that predates it.
 * Returns a human-facing detail when the declaration contradicts
 * [StepBody.Declared.invocation] or [StepBody.Declared.introduces], or `null`
 * when coherent. Declared checks, in order:
 *  1. Only a repeating shape ([BodyExecutionPolicy.Retrying]) may declare
 *     [BodyInvocationPolicy.ZERO_OR_MORE] cardinality.
 *  2. A [BodyExecutionPolicy.Retrying] declaration requires ZERO_OR_MORE.
 *  3. A [BodyExecutionPolicy.Scoped] declaration requires the descriptor to
 *     declare the matching [ContextKind].
 *  4. A [BodyExecutionPolicy.Folding] declaration requires the descriptor to
 *     declare the context kind the fold owns.
 * The converse of (3) is deliberately NOT checked: `CANCELLATION` is shared by
 * `core.timeout` (`Scoped(Deadline)`) and `core.catchError`
 * (`Folding(CONTAINMENT)`), so a declared context kind does not determine the
 * execution shape. The converse of (4) is not checked either, for the same
 * reason: `CANCELLATION` is shared by those two.
*/
private fun incoherenceOf(
    body: StepBody.Declared,
    declared: BodyExecutionPolicy,
): String? {
    val invocations = body.invocation

    if (declared is BodyExecutionPolicy.Retrying && invocations != BodyInvocationPolicy.ZERO_OR_MORE) {
        return "declared Retrying but invocation=$invocations (requires ZERO_OR_MORE)"
    }
    if (invocations == BodyInvocationPolicy.ZERO_OR_MORE &&
        declared !is BodyExecutionPolicy.Retrying &&
        declared !is BodyExecutionPolicy.Parallel
    ) {
        return "declares ZERO_OR_MORE cardinality but execution shape $declared cannot repeat the body"
    }
    if (declared is BodyExecutionPolicy.Scoped) {
        val required = declared.projection.requiredContextKind ?: return null
        if (body.introduces != required) {
            return "declared Scoped(${declared.projection}) requires introduces=$required " +
                "but the body declares ${body.introduces}"
        }
    }
    if (declared is BodyExecutionPolicy.Folding) {
        val required = declared.fold.requiredContextKind
        if (body.introduces != required) {
            return "declared Folding(${declared.fold}) requires introduces=$required " +
                "but the body declares ${body.introduces}"
        }
    }
    return null
}


