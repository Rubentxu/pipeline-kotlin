package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Typed directive observability. The engine's directive seam is the
 * ONLY emitter: [DirectiveAdmitted] fires when a stage's declared directive
 * resolved against the DirectiveRegistry (before the stage starts, before any
 * stage effect); [DirectiveDenied] fires when admission failed closed.
 * `policy` is the closed policy KIND (evaluate/gate/provide-context), never a
 * concrete directive name-driven behaviour: these events are observability of
 * decisions the engine already took, not a second decision channel.
*/
@Serializable
@SerialName("DirectiveAdmitted")
data class DirectiveAdmitted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val directiveKey: String,
    val phase: String,
    val policy: String,
) : DomainEvent {
    override val kind: String get() = "DirectiveAdmitted"
    override fun withSequence(sequence: Long): DirectiveAdmitted = copy(sequence = sequence)
}

/**
 * Emitted when a stage's declared directive failed admission, before the stage
 * started and before any stage effect.
 *
 * The denial is fail-closed: the stage never starts and the run fails. The
 * reason names the directive that was refused and says why, in the words the
 * directive seam used. The absence of this event means no directive of the
 * stage was refused; a stage whose directives were all admitted emits one
 * [DirectiveAdmitted] per directive and no denial.
 */
@Serializable
@SerialName("DirectiveDenied")
data class DirectiveDenied(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val directiveKey: String,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "DirectiveDenied"
    override fun withSequence(sequence: Long): DirectiveDenied = copy(sequence = sequence)
}

/**
 * The observable verdict of a stage's gate composition.
 * Emitted exactly once per stage that declares at least one gate directive,
 * BEFORE the stage's fate is resolved (run, skip, or fail). [satisfied] is the
 * composed verdict; [directiveKeys] lists every gate key that participated, in
 * declaration order; [reason] carries the decided-negative explanation (and is
 * empty when satisfied).
 * Without this event, a satisfied gate and an absent gate are
 * indistinguishable in the stream: an observer could not tell whether a stage
 * ran unconditionally or because its conditions held. This event is
 * observability of a decision already taken; it is not a second decision
 * channel.
*/
@Serializable
@SerialName("GateEvaluated")
data class GateEvaluated(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val directiveKeys: List<String>,
    val satisfied: Boolean,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "GateEvaluated"
    override fun withSequence(sequence: Long): GateEvaluated = copy(sequence = sequence)
}

/**
 * Emitted once per stage whose `post` block planned at least one
 * finalizer, immediately BEFORE the first finalizer step runs and BEFORE the
 * stage's `StageFinished`.
 * This is the DECISION event for `post` (Event Spine category: Decision), the
 * same role `StageSkipped` plays for a `when` gate: without it, which blocks
 * fired and why is not observable from the event stream, and a post step would
 * be indistinguishable from any stage-body step.
 * [selectedConditions] lists the conditions that WILL run, in execution order;
 * [skippedConditions] lists the declared ones that the outcome excluded, in
 * execution order. Both are the `PostCondition` NAMES in the versioned order,
 * so the record is deterministic and replayable.
 * The stage's own outcome is NOT carried here redundantly: `StageFinished`
 * owns that fact; this event owns the selection decision derived from it.
 * Emission authority: the stage interpreter (the canonical coordinator), never
 * a step handler. A post block that plans nothing emits nothing.
*/
@Serializable
@SerialName("PostConditionSelected")
data class PostConditionSelected(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val stageOutcome: String,
    val selectedConditions: List<String>,
    val skippedConditions: List<String>,
) : DomainEvent {
    override val kind: String get() = "PostConditionSelected"
    override fun withSequence(sequence: Long): PostConditionSelected = copy(sequence = sequence)
}
