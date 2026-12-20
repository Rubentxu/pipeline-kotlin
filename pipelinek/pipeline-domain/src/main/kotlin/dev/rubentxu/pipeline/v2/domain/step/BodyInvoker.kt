package dev.rubentxu.pipeline.v2.domain.step

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import kotlinx.serialization.Serializable

/**
 * Serializable identity of a body owned by the engine, referenced by a block
 * Step handler through [BodyInvoker]
 * A [BodyRef] carries ONLY value identity — the canonical deterministic
 * `bodyPath` encoding owned by the durable execution model
 * (`OpId.bodyPath: List<BlockSegment>`). It is stable across process restarts
 * and is the natural correlation key for journal rows, control rows and events.
 * A [BodyRef] MUST NOT capture executable content. Runtime content (a
 * condition lambda, a closure over script state) never serializes and never
 * rides in a ref; it reaches the handler through a separate typed capability
 * bound at dispatch time.
 * Handlers and plugins obtain refs ONLY through [BodyRefs]; unknown encodings
 * fail closed at the engine adapter that resolves the ref.
*/
@JvmInline
@Serializable
value class BodyRef(val encoded: String) {
    init {
        require(encoded.isNotBlank()) { "BodyRef encoded must not be blank" }
    }
}

/**
 * Closed factory surface for [BodyRef]s. The encoding is derived
 * deterministically from the engine-owned `bodyPath` segments, mirroring
 * `BlockSegment`'s canonical format, so the same body lands on the same ref in
 * Every process and restart
*/
object BodyRefs {

    /** The step-list body of a block Step at [bodyPath] (e.g. retry/timeout children). */
    fun childBody(bodyPath: List<BlockSegment>): BodyRef =
        BodyRef(encode(bodyPath, kind = "body"))

    /** A parallel branch body with its deterministic branch index */
    fun branchBody(parentPath: List<BlockSegment>, branchIndex: Int, key: PluginStepId): BodyRef =
        BodyRef(encode(parentPath + BlockSegment("b$branchIndex:${key.value}"), kind = "branch"))

    /** A named body (e.g. a `parallel` named closure) under [parentPath]. */
    fun namedBody(parentPath: List<BlockSegment>, name: String): BodyRef {
        require(name.isNotBlank()) { "namedBody requires a non-blank name" }
        return BodyRef(encode(parentPath + BlockSegment("n:$name"), kind = "named"))
    }

    private fun encode(path: List<BlockSegment>, kind: String): String =
        (listOf(kind) + path.map { it.encoded }).joinToString(separator = "/")
}

/**
 * Reason a body invocation ended in cancellation
 * Closed ADT: cancellation is an execution mechanism and is never
 * reclassified as a step failure.
*/
@Serializable
enum class CancellationReason {
    /** The enclosing deadline (e.g. `core.timeout` scope) expired. */
    Deadline,

    /** A parent scope was cancelled (structured-concurrency propagation). */
    ParentCancelled,

    /** The enclosing run/scope shut down (e.g. process teardown). */
    ScopeShutDown,
}

/**
 * Closed typed outcome of a body invocation through [BodyInvoker]
 * .
 * - [Completed] reuses the closed [StepOutcome] algebra. A
 *   `Completed(StepOutcome.Failure)` is a CONTAINED typed result that block
 *   Steps fold per their declared policy (e.g. `catchError`); it is NOT a
 *   pipeline abort and NOT an invoker failure.
 * - [Cancelled] distinguishes structured cancellation from a step failure;
 *   the engine adapter maps it before `StepOutcome` classification.
 * Invoker infrastructure defects throw; every expected operational outcome is
 * a typed case here.
*/
@Serializable
sealed interface BodyOutcome {

    /**
     * The body ran to its end and produced a step outcome.
     *
     * A failure inside is a CONTAINED result, not an invoker defect: the body
     * failed and the enclosing block Step folds it under its own declared policy.
     * The caller must not reclassify it as a pipeline abort, and it must not
     * read it as a cancellation either.
     */
    data class Completed(val outcome: StepOutcome) : BodyOutcome

    /**
     * The body did not run to its end because something cancelled it.
     *
     * Cancellation keeps its own case because it is an execution mechanism, not
     * a step failure: the caller has to decide whether it propagates, and a
     * failure would tell it the opposite. The reason names which mechanism
     * cancelled the body, so a deadline is distinguishable from a parent that
     * was cancelled itself.
     */
    data class Cancelled(val reason: CancellationReason) : BodyOutcome
}

/**
 * Explicit immutable execution context for one body invocation
 * Pure data derived by the caller — never ambient state, never an owner of
 * Journal, registry, coroutine scope, or process executor (law). The
 * engine adapter projects [patch] into the canonical scope structure
 * (`BlockShellScope`-equivalent); the port does not reimplement scope logic.
 * [decorator] propagates non-context-dimension projection state across the
 * Reentry seam. The default [BodyDecorator.None] keeps every
 * existing call site unchanged: sequential, retrying, credential-leased and
 * plain scoped bodies do not push a decorator frame and stay bit-equivalent.
*/
data class BodyInvocationContext(
    /**
     * Per-attempt identity for retried bodies. When present, the engine appends
     * it to the body path as a deterministic `BlockSegment`, exactly as the
     * Retry dispatch loop does today
*/
    val attempt: AttemptSegment? = null,

    /** Typed execution-scope patch (`dir` / `withEnv` / `withCredentials` projections). */
    val patch: ExecutionContextPatch = ExecutionContextPatch.None,

    /**
     * Carries forward the fact
     * that the body is inside an active scope whose projection declares no
     * `ContextKind` (today: [BodyContextProjection.Timestamps]). Defaults to
     * [BodyDecorator.None] — adding the field does not change the equality
     * semantics of any pre-existing call site.
*/
    val decorator: BodyDecorator = BodyDecorator.None,
) {
    init {
        require(attempt?.index?.let { it >= 1 } ?: true) { "AttemptSegment.index must be >= 1" }
    }
}

/** Identity of one retry attempt of a body */
data class AttemptSegment(val index: Int, val key: PluginStepId = PluginStepId("retry-attempt"))

/**
 * Typed execution-scope patch applied around a body invocation.
 * Closed ADT. Scope patches compose by pure derivation: each patch produces a
 * child context; no parent or sibling context is mutated.
*/
@Serializable
sealed interface ExecutionContextPatch {

    /**
     * No scope to project: the body runs in the context its caller handed it.
     *
     * It is a case and not the absence of one so that "nothing to project" is a
     * thing the runner switches on, rather than something it infers from a
     * nullable field or from a default.
     */
    data object None : ExecutionContextPatch

    /** Runs the body inside [path] (`dir` projection). */
    data class Directory(val path: String) : ExecutionContextPatch

    /** Runs the body with additional environment values (`withEnv` projection). */
    data class Environment(val values: Map<String, String>) : ExecutionContextPatch

    /** Runs the body with a bound credential lease (`withCredentials` projection). */
    data class CredentialLease(val bindingId: String) : ExecutionContextPatch

    /**
     * Runs the body with the tool materializations an activation acquired.
     *
     * The patch carries what the activation already verified; projecting it
     * composes the environment over the parent `PATH` and records only the
     * releases in the context. Acquiring the materializations — and closing
     * their handles when the scope ends — is the preamble's business, as it
     * is for a credential lease.
     */
    data class Tools(
        val materializations: List<dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization>,
    ) : ExecutionContextPatch
}

/**
 * The single typed port by which a block Step handler re-enters the engine to
 * Execute a body (,; concretizes)
 * Supplied to a handler as a capability value under [BODY_INVOKER_CAPABILITY]
 * with fail-closed admission: a handler that declares the capability never runs
 * when the engine has not bound it. Every invocation re-enters the canonical
 * `Invoke → Registry → capability admission → handler → journal/events` path;
 * no per-block dispatch method may exist.
 * Implementations live in the engine adapter; the port itself depends on
 * nothing but the inner domain algebra.
*/
fun interface BodyInvoker {
    suspend fun invoke(body: BodyRef, context: BodyInvocationContext): BodyOutcome
}

/**
 * Capability key under which the engine supplies the [BodyInvoker] port to a
 * handler that re-enters the engine for a DSL body.
 * Neutral owner, mirroring the other capability keys: the runtime capability
 * bridge and any Step definition (core or external plugin) reference the SAME
 * token without the execution seam depending on any concrete Step. Declared in
 * `StepContract.requiredCapabilities`; admission is fail-closed before the
 * handler runs when it is not available.
*/
val BODY_INVOKER_CAPABILITY: StepCapability = StepCapability("bodyInvoker")

/**
 * The public, body-ALREADY-BOUND re-entry port a body Step handler uses
 * (;// as amended)
 * A `BodyExecutionOwner.HANDLER_CONTINUATION` Step receives one of these under
 * [BODY_CONTINUATION_CAPABILITY] and invokes it. The continuation already carries
 * the engine-issued [BodyRef] for that invocation, so the handler never sees, derives or
 * constructs a body identity: it cannot name a body that is not its own, cannot reach a
 * sibling body, and cannot survive past the scope that bound it.
 * ## Why this is one value and not two capabilities
 * The obvious alternative is to hand the handler [BODY_INVOKER_CAPABILITY] plus a
 * `CURRENT_BODY_REF` capability and let it correlate them. That is rejected on purpose: the
 * two would have to come from the same body invocation, and nothing in the type system would
 * say so. One capability that is already bound is one authority, and it is impossible to
 * project one without the other.
 * ```text
 * BodyRef + BodyInvoker          INTERNAL, engine-owned
 *          | bind
 *          v
 * BodyContinuation               PUBLIC, the whole of what a plugin sees
 *          |
 *          v
 * external handler
 * ```
 * A continuation is valid only for the handler invocation that received it. Invoking it after
 * that scope closes is a typed [BodyOutcome.Cancelled], never a stale child dispatch.
 * The context is explicit rather than defaulted because a Kotlin functional interface cannot
 * carry a default value on its abstract method, and an explicit parameter is the honest
 * reading anyway: a body invocation always has a context, even when that context is the plain
 * `BodyInvocationContext()`.
*/
fun interface BodyContinuation {
    suspend fun invoke(context: BodyInvocationContext): BodyOutcome
}

/**
 * Capability key under which the engine supplies the [BodyContinuation] for the body of the
 * Step being executed, to a handler that declares
 * [BodyExecutionOwner.HANDLER_CONTINUATION].
 * A Step declaring this capability without that owner, or an owner without the capability, is
 * an incoherent declaration rejected fail-closed at admission — the same discipline as every
 * Other capability, and the same rule that a declared capability the engine did not
 * bind keeps the handler from running at all.
*/
val BODY_CONTINUATION_CAPABILITY: StepCapability = StepCapability("bodyContinuation")
