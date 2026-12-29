package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * A compatibility shape naming an agent label and an optional remote URI.
 *
 * No producer emits it, and the reason is that its payload is a label plus an
 * optional remote URI, neither of which can express the semantics that
 * actually exist: `LocalAny` has no label, and a `CapabilitySet` requirement is
 * not a label at all. Emitting it for those would mean inventing a label,
 * which is the "metadata accepted but never interpreted" shape the contract
 * forbids. [ExecutionTargetResolved] carries the declared requirement and the
 * target that satisfied it instead, so an observer can tell a satisfied
 * requirement from an absent one.
 *
 * The shape is part of a published surface, so it stays: a consumer that meets
 * this kind learns that the shape exists, not that a resolution happened.
 *
 * [ExecutionTargetResolved] is the shape that expresses every case of the
 * requirement hierarchy, and it is the one to reach for.
 */
@Deprecated(
    "Superseded by ExecutionTargetResolved; never had a producer and its label-shaped " +
        "payload cannot express LocalAny or CapabilitySet.",
)
@Serializable
@SerialName("AgentResolved")
data class AgentResolved(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val agentLabel: String,
    @Serializable(with = OptionalStringWireSerializer::class)
    val remoteUri: String? = null,
) : DomainEvent {
    override val kind: String get() = "AgentResolved"
    override fun withSequence(sequence: Long): AgentResolved = copy(sequence = sequence)
}

/**
 * Emitted when a declared execution-target requirement is RESOLVED to a
 * concrete target, before the stage body runs.
 * Both halves are carried as data: [requirement] is the declared constraint,
 * [targetId] is what satisfied it. An observer therefore cannot confuse a stage
 * that asked for nothing with a stage that asked and was refused — the refusal
 * is a [DirectiveDenied], and the absence of this event means the requirement
 * was never declared.
 * [requirement] is the encoded wire form rather than a parsed type on purpose:
 * this module is the event vocabulary and does not depend on the directive
 * kernel, so it cannot name `ExecutionTargetRequirement` without an inward
 * dependency. The value is the same canonical encoding the runtime decoded, so
 * an observer comparing it against the script sees exactly what was declared.
*/
@Serializable
@SerialName("ExecutionTargetResolved")
data class ExecutionTargetResolved(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val directiveKey: String,
    val requirement: String,
    val targetId: String,
) : DomainEvent {
    override val kind: String get() = "ExecutionTargetResolved"
    override fun withSequence(sequence: Long): ExecutionTargetResolved = copy(sequence = sequence)
}

/**
 * Emitted when a parallel branch starts execution.
*/
@Serializable
@SerialName("ParallelBranchStarted")
data class ParallelBranchStarted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val branchIndex: Int,
    val branchName: String,
    val parentStageIndex: Int,
) : DomainEvent {
    override val kind: String get() = "ParallelBranchStarted"
    override fun withSequence(sequence: Long): ParallelBranchStarted = copy(sequence = sequence)
}

/**
 * Emitted when a parallel branch finishes execution.
*/
@Serializable
@SerialName("ParallelBranchFinished")
data class ParallelBranchFinished(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val branchIndex: Int,
    val branchName: String,
    val parentStageIndex: Int,
    val outcome: String,
) : DomainEvent {
    override val kind: String get() = "ParallelBranchFinished"
    override fun withSequence(sequence: Long): ParallelBranchFinished = copy(sequence = sequence)
}

/**
 * Emitted when a retry attempt starts.
*/
@Serializable
@SerialName("RetryAttemptStarted")
data class RetryAttemptStarted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val attemptNumber: Int,
    val maxAttempts: Int,
    val stepName: String,
    val stepType: String,
    val stageIndex: Int,
    val stepIndex: Int,
) : DomainEvent {
    override val kind: String get() = "RetryAttemptStarted"
    override fun withSequence(sequence: Long): RetryAttemptStarted = copy(sequence = sequence)
}

/**
 * Emitted when a retry attempt finishes.
*/
@Serializable
@SerialName("RetryAttemptFinished")
data class RetryAttemptFinished(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val attemptNumber: Int,
    val maxAttempts: Int,
    val stepName: String,
    val stepType: String,
    val stageIndex: Int,
    val stepIndex: Int,
    val outcome: String,
) : DomainEvent {
    override val kind: String get() = "RetryAttemptFinished"
    override fun withSequence(sequence: Long): RetryAttemptFinished = copy(sequence = sequence)
}

/**
 * Emitted when a timeout is scheduled for a step or stage.
*/
@Serializable
@SerialName("TimeoutScheduled")
data class TimeoutScheduled(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val timeoutSeconds: Long,
    val timeoutAction: String,
    @Serializable(with = OptionalStringWireSerializer::class)
    val stepName: String? = null,
    @Serializable(with = OptionalStringWireSerializer::class)
    val stepType: String? = null,
    @Serializable(with = AbsentIntWireSerializer::class)
    val stageIndex: Int? = null,
    @Serializable(with = AbsentIntWireSerializer::class)
    val stepIndex: Int? = null,
) : DomainEvent {
    override val kind: String get() = "TimeoutScheduled"
    override fun withSequence(sequence: Long): TimeoutScheduled = copy(sequence = sequence)
}

// =============================================================================
// Timeout event
// =============================================================================

/**
 * Emitted when a timeout deadline is exceeded and the block is interrupted.
 * @param stageOrStep The stage or step name (e.g., "step:sh" or "stage:build")
 * @param action The action taken ("interrupt")
 * @param durationMs The elapsed time since timeout started (ms)
*/
@Serializable
@SerialName("TimeoutTriggered")
data class TimeoutTriggered(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageOrStep: String,
    val action: String,
    val durationMs: Long,
) : DomainEvent {
    override val kind: String get() = "TimeoutTriggered"
    override fun withSequence(sequence: Long): TimeoutTriggered = copy(sequence = sequence)
}
