package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Emitted when a script file is loaded via `load(path)` step.
 * @param path Workspace-relative path to the loaded script
 * @param stepCount Number of steps appended (0 for re-entrant no-op)
 * @param sha256 SHA-256 of the loaded file content
*/
@Serializable
@SerialName("WorkflowLoaded")
data class WorkflowLoaded(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val path: String,
    val stepCount: Int,
    val sha256: String,
) : DomainEvent {
    override val kind: String get() = "WorkflowLoaded"
    override fun withSequence(sequence: Long): WorkflowLoaded = copy(sequence = sequence)
}

/**
 * Emitted on each poll iteration of a `waitUntil` step.
 *
 * ONE event per attempt: the record of the poll that ran, not an advance
 * notice about one. The attempt's own verdict travels with it, so the event
 * stream and the console cannot report a poll that has not happened yet.
 *
 * @param attempt 1-based attempt number
 * @param durationMs Elapsed time of THIS poll (ms)
 * @param conditionResult Whether the condition returned true this iteration
*/
@Serializable
@SerialName("WaitUntilPolled")
data class WaitUntilPolled(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val attempt: Int,
    val durationMs: Long,
    val conditionResult: Boolean,
) : DomainEvent {
    override val kind: String get() = "WaitUntilPolled"
    override fun withSequence(sequence: Long): WaitUntilPolled = copy(sequence = sequence)
}

/**
 * Emitted when a `waitUntil` step completes (success or deadline exceeded).
 * @param totalAttempts Total number of poll attempts
 * @param totalDurationMs Total elapsed time (ms)
 * @param outcome "completed" or "deadline-exceeded"
*/
@Serializable
@SerialName("WaitUntilCompleted")
data class WaitUntilCompleted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val totalAttempts: Int,
    val totalDurationMs: Long,
    val outcome: String,
) : DomainEvent {
    override val kind: String get() = "WaitUntilCompleted"
    override fun withSequence(sequence: Long): WaitUntilCompleted = copy(sequence = sequence)
}

// =============================================================================
// Pwd, isUnix, waitUntil
// =============================================================================

/**
 * Emitted when `pwd()` resolves the current workspace path.
 * @param path The resolved absolute path
 * @param workspaceRoot The durable workspace root used for resolution
 * @param sha256 SHA-256 of the resolved path string (for replay fingerprinting)
*/
@Serializable
@SerialName("PwdResolved")
data class PwdResolved(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val path: String,
    val workspaceRoot: String,
    val sha256: String,
) : DomainEvent {
    override val kind: String get() = "PwdResolved"
    override fun withSequence(sequence: Long): PwdResolved = copy(sequence = sequence)
}

/**
 * Emitted when `isUnix()` detects the operating system type.
 * @param isUnix True if the OS is Unix-like (Linux, macOS, Darwin)
 * @param osName The raw os.name system property value
 * @param sha256 SHA-256 of the osName string (for replay fingerprinting)
*/
@Serializable
@SerialName("UnixDetected")
data class UnixDetected(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val isUnix: Boolean,
    val osName: String,
    val sha256: String,
) : DomainEvent {
    override val kind: String get() = "UnixDetected"
    override fun withSequence(sequence: Long): UnixDetected = copy(sequence = sequence)
}

// =============================================================================
// Milestone events
// =============================================================================

/**
 * Emitted when a milestone is reached (ordinal > previously reached ordinal).
 * @param ordinal The milestone ordinal
 * @param label The milestone label (null if not provided)
*/
@Serializable
@SerialName("MilestoneReached")
data class MilestoneReached(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val ordinal: Int,
    @Serializable(with = OptionalStringWireSerializer::class)
    val label: String? = null,
) : DomainEvent {
    override val kind: String get() = "MilestoneReached"
    override fun withSequence(sequence: Long): MilestoneReached = copy(sequence = sequence)
}

/**
 * Emitted when a milestone is aborted (ordinal <= previously reached ordinal).
 * In Jenkins, older ordinals abort older builds. In local single-run model,
 * this is recorded-only (no inner step abortion).
 * @param ordinal The milestone ordinal that was aborted
 * @param reason The reason for abortion (e.g., "ordinal-already-reached")
*/
@Serializable
@SerialName("MilestoneAborted")
data class MilestoneAborted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val ordinal: Int,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "MilestoneAborted"
    override fun withSequence(sequence: Long): MilestoneAborted = copy(sequence = sequence)
}

// =============================================================================
// Output-decorator events — timestamps
// =============================================================================

/**
 * Emitted when entering a timestamps block.
*/
@Serializable
@SerialName("TimestampsEntered")
data class TimestampsEntered(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
) : DomainEvent {
    override val kind: String get() = "TimestampsEntered"
    override fun withSequence(sequence: Long): TimestampsEntered = copy(sequence = sequence)
}

/**
 * Emitted when exiting a timestamps block.
*/
@Serializable
@SerialName("TimestampsExited")
data class TimestampsExited(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
) : DomainEvent {
    override val kind: String get() = "TimestampsExited"
    override fun withSequence(sequence: Long): TimestampsExited = copy(sequence = sequence)
}
