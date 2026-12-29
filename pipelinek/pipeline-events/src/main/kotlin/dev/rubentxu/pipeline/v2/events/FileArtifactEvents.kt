package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

// =============================================================================
// Jenkins File + Artefact Events
// =============================================================================

/**
 * Entry for a single archived artifact file.
 * @param runId Run ID
 * @param stageName Stage name
 * @param relPath Path relative to workspace root
 * @param sha256 SHA-256 hex digest of the file
 * @param size Size in bytes
 * @param archivedAt When the file was archived
 * @param captureId Identity of THE CAPTURE that produced this entry, minted per capture
 *   and never shared between two captures. It is the durable public projection of the
 *   capture identity the archive receipt carries: two captures under one visible name
 *   stay distinguishable through it, and a consumer resolves a capture — never just
 *   bytes — by pairing it with [sha256]. Null says so explicitly: entries written
 *   before captures carried an identity, and entries a legacy direct-layout consumer
 *   derives from the retention files themselves (like the tar-based local store),
 *   name no capture. Such an entry is still a true statement about bytes
 *   ([sha256], [size]) at a visible position ([relPath]); it simply authorizes no
 *   capture-scoped read, and a consumer must not invent an identity for it.
*/
@Serializable
data class ArtifactEntry(
    val runId: String,
    val stageName: String,
    val relPath: String,
    val sha256: String,
    val size: Long,
    @Serializable(with = InstantWireSerializer::class)
    val archivedAt: Instant,
    val captureId: String? = null,
)

/**
 * Emitted when a writeFile step completes successfully.
 * Payload is restricted to path + sha256 + size — NEVER text/content/bytes.
 * No secret material.
 * @param runId Run ID
 * @param occurredAt Timestamp
 * @param path Resolved absolute path of the written file
 * @param sha256 SHA-256 hex digest of the file content
 * @param size Size in bytes
 * @param atomicallyMoved True if ATOMIC_MOVE succeeded; false if cross-fs fallback was used
*/
@Serializable
@SerialName("FileWritten")
data class FileWritten(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    @Serializable(with = PathWireSerializer::class)
    val path: java.nio.file.Path,
    val sha256: String,
    val size: Long,
    val atomicallyMoved: Boolean,
) : DomainEvent {
    override val kind: String get() = "FileWritten"
    override fun withSequence(sequence: Long): FileWritten = copy(sequence = sequence)
}

/**
 * Emitted when a readFile step executes.
 * Payload is restricted to path + sha256 + size — NEVER text/content/bytes.
 * No secret material.
 * readText is captured ONLY for files created within the same run (writeFile→readFile pipeline).
 * Files read from outside the run have exists=false and no bytes captured.
 * @param runId Run ID
 * @param occurredAt Timestamp
 * @param path Resolved absolute path of the file
 * @param sha256 SHA-256 hex digest (null if file does not exist)
 * @param size Size in bytes (null if file does not exist)
*/
@Serializable
@SerialName("FileRead")
data class FileRead(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    @Serializable(with = PathWireSerializer::class)
    val path: java.nio.file.Path,
    val sha256: String? = null,
    val size: Long? = null,
) : DomainEvent {
    override val kind: String get() = "FileRead"
    override fun withSequence(sequence: Long): FileRead = copy(sequence = sequence)
}

/**
 * Emitted when a fileExists step executes
 * Payload restricted to path + exists flag — no content, no bytes.
 * Single emitter: the workspace-operations application adapter.
 * @param path Resolved absolute path checked
 * @param exists Whether the file exists (path guard may force false)
*/
@Serializable
@SerialName("FileExistsChecked")
data class FileExistsChecked(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    @Serializable(with = PathWireSerializer::class)
    val path: java.nio.file.Path,
    val exists: Boolean,
) : DomainEvent {
    override val kind: String get() = "FileExistsChecked"
    override fun withSequence(sequence: Long): FileExistsChecked = copy(sequence = sequence)
}

/**
 * Identifies one publication without changing file identity or access rights.
 * Version 1 classifies captures as `artifact` or `junit`. Unknown versions or values
 * must not be interpreted as a known classification; absent operation or attempt is unknown.
 */
@Serializable
data class ArtifactPublication(
    val version: Int,
    val publicationId: String,
    val operationId: String? = null,
    val attempt: Int? = null,
    val classification: String,
)

/**
 * Records a successful artifact publication as one event containing file metadata, not file bytes.
 * Publication metadata may be absent for events written without it; absence does not imply a class.
 * File identity and access rights are unaffected by publication metadata.
 */
@Serializable
@SerialName("ArtifactArchived")
data class ArtifactArchived(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val files: List<ArtifactEntry>,
    val publication: ArtifactPublication? = null,
) : DomainEvent {
    /** Retains the constructor used by consumers compiled before publication metadata existed. */
    constructor(eventId: String, runId: String, sequence: Long, occurredAt: Instant, files: List<ArtifactEntry>) :
        this(eventId, runId, sequence, occurredAt, files, null)

    /** Preserves the five-field copy used by older compiled consumers. */
    fun copy(eventId: String, runId: String, sequence: Long, occurredAt: Instant, files: List<ArtifactEntry>): ArtifactArchived =
        copy(eventId, runId, sequence, occurredAt, files, publication)

    /** Provides the serializer and the legacy default-copy bridge for archived events. */
    companion object {
        /** Implements the default-argument bridge used by older compiled consumers. */
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun `copy$default`(
            event: ArtifactArchived, eventId: String?, runId: String?, sequence: Long,
            occurredAt: Instant?, files: List<ArtifactEntry>?, mask: Int, marker: Any?,
        ): ArtifactArchived = event.copy(
            if (mask and 1 != 0) event.eventId else requireNotNull(eventId),
            if (mask and 2 != 0) event.runId else requireNotNull(runId),
            if (mask and 4 != 0) event.sequence else sequence,
            if (mask and 8 != 0) event.occurredAt else requireNotNull(occurredAt),
            if (mask and 16 != 0) event.files else requireNotNull(files),
        )
    }

    override val kind: String get() = "ArtifactArchived"
    override fun withSequence(sequence: Long): ArtifactArchived = copy(sequence = sequence)
}

/**
 * Emitted when archiveArtifacts fails (glob mismatch with allowEmptyArchive=false, or I/O error).
 * The reason is passed through SecretPatternRegistry.scrub BEFORE emit.
 * No secret material in reason field.
 * @param runId Run ID
 * @param occurredAt Timestamp
 * @param reason Scrubbed failure reason
*/
@Serializable
@SerialName("ArtifactArchiveFailed")
data class ArtifactArchiveFailed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "ArtifactArchiveFailed"
    override fun withSequence(sequence: Long): ArtifactArchiveFailed = copy(sequence = sequence)
}
