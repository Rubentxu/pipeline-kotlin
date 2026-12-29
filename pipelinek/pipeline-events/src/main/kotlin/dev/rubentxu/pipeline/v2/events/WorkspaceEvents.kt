package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

// =============================================================================
// Workflow-control events
// =============================================================================

/**
 * Emitted when entering a dir block (cwd changes).
 * @param path The directory path entered
 * @param previousPath The previous working directory (for restore on exit)
*/
@Serializable
@SerialName("DirEntered")
data class DirEntered(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val path: String,
    val previousPath: String,
) : DomainEvent {
    override val kind: String get() = "DirEntered"
    override fun withSequence(sequence: Long): DirEntered = copy(sequence = sequence)
}

/**
 * Emitted when exiting a dir block (cwd restored).
 * @param path The directory path exited
 * @param restoredTo The working directory after restoration
*/
@Serializable
@SerialName("DirExited")
data class DirExited(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val path: String,
    val restoredTo: String,
) : DomainEvent {
    override val kind: String get() = "DirExited"
    override fun withSequence(sequence: Long): DirExited = copy(sequence = sequence)
}

// =============================================================================
// Workspace-cleanup events
// =============================================================================

/**
 * Emitted when deleteDir completes (atomically erases workspace contents).
 * Idempotent: re-execution on already-deleted path emits deletedCount=0 with same sha.
 * @param path The directory path that was deleted (workspace-relative)
 * @param deletedCount Number of files/directories deleted (0 if already deleted)
 * @param sha256 SHA-256 hex.deleted marker file content
*/
@Serializable
@SerialName("DirDeleted")
data class DirDeleted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val path: String,
    val deletedCount: Int,
    val sha256: String,
) : DomainEvent {
    override val kind: String get() = "DirDeleted"
    override fun withSequence(sequence: Long): DirDeleted = copy(sequence = sequence)
}

/**
 * Emitted when cleanWs completes (selective workspace cleanup with glob patterns).
 * @param deletedFiles Number of files deleted
 * @param deletedDirs Number of directories deleted (recursive, includes now-empty parents)
 * @param patterns Ant-style glob patterns applied (empty list = delete all non-.v2)
 * @param sha256 SHA-256 hex.cleaned marker file content
*/
@Serializable
@SerialName("WsCleaned")
data class WsCleaned(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val deletedFiles: Int,
    val deletedDirs: Int,
    val patterns: List<String>,
    val sha256: String,
) : DomainEvent {
    override val kind: String get() = "WsCleaned"
    override fun withSequence(sequence: Long): WsCleaned = copy(sequence = sequence)
}
