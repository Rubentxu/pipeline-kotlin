package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * The five `core.lock` events (`Dir*`/`Milestone*` convention,
 * MilestoneReached shape). Emission authority:
 * the `core.lock` handler, through `EVENT_SINK_CAPABILITY`.
 * No sensitive payload: `resource` is a pipeline-author-declared resource name.
*/
@Serializable
@SerialName("LockRequested")
data class LockRequested(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val resource: String,
    @Serializable(with = OptionalStringWireSerializer::class)
    val reason: String? = null,
    val skipIfLocked: Boolean,
) : DomainEvent {
    override val kind: String get() = "LockRequested"
    override fun withSequence(sequence: Long): LockRequested = copy(sequence = sequence)
}

/**
 * Emitted when this run takes the lock on the named resource, before the
 * locked body runs.
 *
 * The owner of the hold is the execution lane, not the run and not the step:
 * the lane is the run plus its parallel lineage, so two parallel branches of
 * one run contend with each other. The event names the resource and the run
 * that emitted it. A [LockReleased] closes it, and the release happens on
 * every terminal of the body, so a body that failed still ends in a release.
 */
@Serializable
@SerialName("LockAcquired")
data class LockAcquired(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val resource: String,
) : DomainEvent {
    override val kind: String get() = "LockAcquired"
    override fun withSequence(sequence: Long): LockAcquired = copy(sequence = sequence)
}

/**
 * Emitted when the hold on the named resource ends, whatever the body did.
 *
 * The release belongs to the acquisition: it happens on every terminal of the
 * locked body — completed, failed or cancelled — so a reader that sees an
 * acquisition always finds the release that closes it.
 */
@Serializable
@SerialName("LockReleased")
data class LockReleased(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val resource: String,
) : DomainEvent {
    override val kind: String get() = "LockReleased"
    override fun withSequence(sequence: Long): LockReleased = copy(sequence = sequence)
}

/** `skipIfLocked` with the resource held: nothing ran, the step succeeded. */
@Serializable
@SerialName("LockSkipped")
data class LockSkipped(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val resource: String,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "LockSkipped"
    override fun withSequence(sequence: Long): LockSkipped = copy(sequence = sequence)
}

/** The resource was not obtained: timeout or cancellation while waiting. */
@Serializable
@SerialName("LockAcquireFailed")
data class LockAcquireFailed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val resource: String,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "LockAcquireFailed"
    override fun withSequence(sequence: Long): LockAcquireFailed = copy(sequence = sequence)
}
