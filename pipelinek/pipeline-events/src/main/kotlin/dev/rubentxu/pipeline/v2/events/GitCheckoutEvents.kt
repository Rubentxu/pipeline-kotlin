package dev.rubentxu.pipeline.v2.events

import dev.rubentxu.pipeline.v2.domain.CredentialsRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

// =============================================================================
// SCM Events
// =============================================================================

/**
 * Emitted when a git checkout step starts.
 * BEFORE git ls-remote / clone / fetch — credentials are resolved but NOT yet used.
 * Carries typed [credentialsRef] which is a CredentialsRef, NOT secret bytes.
 * No secret material in event fields.
 * @param url Repository URL
 * @param branch Branch being checked out
 * @param credentialsRef Typed carrier for credentials (not secret bytes)
*/
@Serializable
@SerialName("GitCheckoutStarted")
data class GitCheckoutStarted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val url: String,
    val branch: String,
    val credentialsRef: CredentialsRef? = null,
) : DomainEvent {
    override val kind: String get() = "GitCheckoutStarted"
    override fun withSequence(sequence: Long): GitCheckoutStarted = copy(sequence = sequence)
}

/**
 * Emitted when a git checkout completes successfully.
 * After SHA-equality no-op OR fetch+reset --hard.
 * No secret material.
 * @param url Repository URL
 * @param branch Branch that was checked out
 * @param sha Final SHA at HEAD after checkout
 * @param changelogPath Path to changelog.txt (empty string if changelog=false)
 * @param durationMs Time taken in milliseconds
*/
@Serializable
@SerialName("GitCheckoutCompleted")
data class GitCheckoutCompleted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val url: String,
    val branch: String,
    val sha: String,
    val changelogPath: String,
    val durationMs: Long,
) : DomainEvent {
    override val kind: String get() = "GitCheckoutCompleted"
    override fun withSequence(sequence: Long): GitCheckoutCompleted = copy(sequence = sequence)
}

/**
 * Emitted when a git checkout fails.
 * After non-zero exit from clone/fetch/reset.
 * Reason field is stderr first 256 chars (non-ASCII stripped),
 * not secret material.
 * @param url Repository URL
 * @param branch Branch that failed
 * @param reason stderr first 256 chars, non-ASCII stripped
 * @param exitCode git exit code
*/
@Serializable
@SerialName("GitCheckoutFailed")
data class GitCheckoutFailed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val url: String,
    val branch: String,
    val reason: String,
    val exitCode: Int,
) : DomainEvent {
    override val kind: String get() = "GitCheckoutFailed"
    override fun withSequence(sequence: Long): GitCheckoutFailed = copy(sequence = sequence)
}

/**
 * Emitted when git ls-remote detects the remote SHA has changed.
 * Synchronous poll (no daemon) — emitted before fetch decision.
 * No secret material.
 * @param url Repository URL
 * @param branch Branch being polled
 * @param previousSha SHA from last poll (null for first poll)
 * @param newSha Current remote SHA
*/
@Serializable
@SerialName("GitPollChanged")
data class GitPollChanged(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val url: String,
    val branch: String,
    val previousSha: String? = null,
    val newSha: String,
) : DomainEvent {
    override val kind: String get() = "GitPollChanged"
    override fun withSequence(sequence: Long): GitPollChanged = copy(sequence = sequence)
}
