package dev.rubentxu.pipeline.v2.events

import dev.rubentxu.pipeline.v2.domain.BoundPurpose
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Emitted when a credential scope is entered and a credential is bound
 * Audit trail: documents that a credential was bound to the execution environment.
 * No secret value, secret bytes, or secret field names cross the DSL/event boundary.
 * @param credentialsId The bound credential ID (structural carrier)
 * @param purpose How the credential is injected (ENV / FILE / VALUE)
*/
@Serializable
@SerialName("CredentialBound")
data class CredentialBound(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val credentialsId: CredentialsId,
    val purpose: BoundPurpose,
) : DomainEvent {
    override val kind: String get() = "CredentialBound"
    override fun withSequence(sequence: Long): CredentialBound = copy(sequence = sequence)
}

/**
 * Emitted when a bound credential is used — env injection or returnStdout delivery
 * Audit trail: documents each use of a bound credential.
 * @param credentialsId The credential ID used
 * @param purpose How the credential was injected
 * @param stepIndex The step that triggered the use
*/
@Serializable
@SerialName("CredentialUsed")
data class CredentialUsed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val credentialsId: CredentialsId,
    val purpose: BoundPurpose,
    val stepIndex: Int,
) : DomainEvent {
    override val kind: String get() = "CredentialUsed"
    override fun withSequence(sequence: Long): CredentialUsed = copy(sequence = sequence)
}

/**
 * Emitted when a credential scope exits and all bound credentials are released
 * Audit trail: documents that credentials were unbound and handles wiped.
 * Emitted exactly once per withCredentials block on scope exit (success/failure/interrupt).
 * @param credentialsId The unbound credential ID
*/
@Serializable
@SerialName("CredentialUnbound")
data class CredentialUnbound(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val credentialsId: CredentialsId,
) : DomainEvent {
    override val kind: String get() = "CredentialUnbound"
    override fun withSequence(sequence: Long): CredentialUnbound = copy(sequence = sequence)
}
