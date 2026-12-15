package dev.rubentxu.pipeline.v2.domain

import dev.rubentxu.pipeline.v2.domain.durable.Effect
import dev.rubentxu.pipeline.v2.domain.durable.RecoveryPolicy
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy

/**
 * Static metadata for one plugin step kind.
 * The descriptor belongs to the domain so compiled definitions, the SDK
 * generator, validation, execution planning, and graph projection share one
 * contract. It does not carry command payload or runtime state.
 * ## Pre-decode durable metadata
 * The descriptor is the SINGLE source of pre-decode metadata that the durable protocol
 * may need BEFORE typed input decode. That set is:
 *  - [effects]            — durable side-effect classification (drives replay policy)
 *  - [replayPolicy]       — declared replay/reuse strategy
 *  - [recoveryPolicy]     — declared recovery/reconciliation behaviour for RUNNING
 *                            journaled operations (e.g. `ExternalSubprocess` for `core.sh`)
 * Putting all three on the descriptor lets the registry metadata resolver
 * propagate them 1:1 without per-Step branches.
 * Defaults preserve backward compatibility: `core.echo` and other Steps that do not
 * need a typed recovery path keep `recoveryPolicy = RecoveryPolicy.None`.
*/
data class StepDescriptor(
    val stepId: String,
    val name: String,
    val configRef: String,
    val pluginId: String = "core",
    val pluginVersion: String = "0.0.0",
    val apiVersion: String = "v1",
    val executionLocation: ExecutionLocation = ExecutionLocation.WORKER,
    /**
     * The JSON Schema of the arguments the Step accepts.
     *
     * It is [StepSchema.UNDECLARED] when nobody declared them: a family that
     * declares its arguments states them here, and the catalogue publishes no
     * schema for a family that says nothing, so that a reader can tell "this
     * Step takes no arguments" from "nobody said".
     */
    val inputSchema: String = StepSchema.UNDECLARED,
    /**
     * The JSON Schema of the values the Step produces.
     *
     * It follows the same convention as [inputSchema]: the empty schema means
     * that nobody declared them.
     */
    val outputSchema: String = StepSchema.UNDECLARED,
    val requiredCapabilities: List<String> = emptyList(),
    val effects: List<Effect> = emptyList(),
    val replayPolicy: ReplayPolicy = ReplayPolicy.MEMOIZED,
    /** Pre-decode recovery declaration. See [RecoveryPolicy]. */
    val recoveryPolicy: RecoveryPolicy = RecoveryPolicy.None,
    val idempotencyModel: String = "",
    val timeoutModel: String = "",
    val jenkinsSurface: String = "",
    val securityProfile: String = "",
    val deprecation: String = "",
    /**
     * The body this Step kind declares (body metadata, one typed value since
     * See [StepBody] for the ADT, its laws, and what it makes
     * unrepresentable.
     * [StepBody.None] is the total default: a Step that declares nothing is terminal.
     * A body Step states its cardinality, its execution owner and its execution shape
     * explicitly. None of the three is defaulted, so "this Step takes a body and nobody
     * owns it" has no spelling, and a body row that forgot its owner cannot silently
     * acquire canonical semantics.
     * The declared policy is resolved by a pure function over the open StepRegistry
     * ([dev.rubentxu.pipeline.v2.domain.step.resolveBodyExecutionPolicy]) and rejected
     * fail-closed when the Step is unknown, the row incoherent with
     * [StepBody.Declared.invocation] / [StepBody.Declared.introduces], or the shape not
     * executable by the current engine build
     * ([dev.rubentxu.pipeline.v2.domain.step.BodyExecutionSupport]).
*/
    val body: StepBody = StepBody.None,
    /**
     * The divergence of this Step with the equivalent in Jenkins, with its motive.
     *
     * The field is declared HERE, beside the other facts of the Step, because
     * the divergence is a fact of the Step and not of the catalogue: the
     * catalogue reads it, and a catalogue that carried its own copy of it would
     * be a second authority for a fact the descriptor already owns.
     *
     * It is empty when there is nothing to declare: the Step has no equivalent
     * in Jenkins and the reason why is written here, or the equivalent behaves
     * exactly as the Jenkins one does. A Step that has an equivalent and a
     * divergence carries both, and the divergence says WHICH difference the
     * reader is going to meet.
     */
    val jenkinsDivergence: String = "",
) {
    /** Legacy terminology retained for consumers of the legacy definition model. */
    val id: String get() = stepId

    /** Legacy terminology retained for consumers of the legacy definition model. */
    val type: String get() = name
}

/**
 * Policy for how many times body children may be invoked.
*/
sealed interface BodyInvocationPolicy {
    /** Body children are invoked exactly once (e.g., catchError). */
    data object ONCE : BodyInvocationPolicy

    /** Body children may be invoked zero or more times (e.g., retry). */
    data object ZERO_OR_MORE : BodyInvocationPolicy

    /** Body children are invoked at most once (e.g., warnError). */
    data object AT_MOST_ONCE : BodyInvocationPolicy
}

/**
 * Kind of context introduced by a block step.
*/
sealed interface ContextKind {
    /**
     * The body runs with an environment overlay projected around it.
     *
     * A descriptor declares this kind when its body executes under
     * [dev.rubentxu.pipeline.v2.domain.step.BodyContextProjection.Environment].
     * The overlay's values arrive as decoded input, never as part of the
     * declaration, so the kind names the dimension and not the content.
     */
    data object ENVIRONMENT : ContextKind

    /**
     * The body runs with a working directory projected around it.
     *
     * The directory is decoded input: the declaration says which dimension is
     * in scope, so two runs of the same step kind project whatever their own
     * input says.
     */
    data object CWD : ContextKind

    /**
     * The body runs under a bound credential lease.
     *
     * The lease is bound by the credential scope preamble rather than by the
     * overlay derivation, so this kind names the dimension the scope owns and
     * nothing about how the lease is obtained.
     */
    data object CREDENTIALS : ContextKind

    /**
     * The body runs at most once, and its outcome is turned into a published
     * warning.
     *
     * The scope ends UNSTABLE whatever the body produced, which is what
     * distinguishes a decoration from a containment.
     */
    data object OUTPUT_DECORATOR : ContextKind

    /**
     * The scope decides what an interruption of the body means.
     *
     * Two shapes share this dimension: a deadline that ends the body, and a
     * containment that absorbs the body's failure. The declaration states
     * which one it is, so the kind alone says only that interruption is in
     * scope here.
     */
    data object CANCELLATION : ContextKind

    /**
     * The body runs with tools activated around it.
     *
     * The activation is acquired when the body starts and released when it
     * ends; this kind names the dimension the scope owns and nothing about
     * where the tools are installed. The frame the scope pushes records the
     * identities of the releases it activated, never their paths.
     */
    data object TOOLS : ContextKind

    /**
     * The body runs with a reusable environment activated around it.
     *
     * The activation resolves its definition when the body starts and
     * acquires what the definition declares — tools, plain variables and
     * credential references — under one precedence rule. This kind names
     * that dimension: it is neither the plain environment overlay nor the
     * credential lease alone, because the scope owns all three together and
     * releases them together.
     */
    data object ENVIRONMENT_ACTIVATION : ContextKind
}
