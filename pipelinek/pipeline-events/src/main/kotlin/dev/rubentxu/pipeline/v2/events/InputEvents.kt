package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * The four `core.input` events.
 * Emission authority: the `core.input` handler, through the event sink
 * capability. No sensitive payload: `message` is written by the pipeline author.
 * [InputProceed] and [InputAborted] carry a `submitter` that is ATTRIBUTION, not
 * authorization: this runner is headless and has no user database to check
 * against. Publishing it as if it were an identity would be a lie a later reader
 * would build on.
*/
@Serializable
@SerialName("InputRequested")
data class InputRequested(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val message: String,
    @Serializable(with = OptionalStringWireSerializer::class)
    val submitter: String? = null,
    @Serializable(with = OptionalStringWireSerializer::class)
    val id: String? = null,
) : DomainEvent {
    override val kind: String get() = "InputRequested"
    override fun withSequence(sequence: Long): InputRequested = copy(sequence = sequence)
}

/**
 * Emitted when the answer to an input question is "proceed", before the input
 * body runs.
 *
 * The submitter names who answered, not an identity the runner verified: this
 * runner is headless and checks the name against nothing. The message is the
 * answer's own text, when the answer carried one.
 */
@Serializable
@SerialName("InputProceed")
data class InputProceed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    @Serializable(with = OptionalStringWireSerializer::class)
    val submitter: String? = null,
    @Serializable(with = OptionalStringWireSerializer::class)
    val message: String? = null,
) : DomainEvent {
    override val kind: String get() = "InputProceed"
    override fun withSequence(sequence: Long): InputProceed = copy(sequence = sequence)
}

/**
 * Emitted when the answer to an input question is "abort", and the input body
 * does not run.
 *
 * An abort is the author saying the rest of the block must not happen, so the
 * body that does not run is the meaning of the event and not a missing effect.
 * The submitter names who answered; the message carries the answer's text.
 */
@Serializable
@SerialName("InputAborted")
data class InputAborted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    @Serializable(with = OptionalStringWireSerializer::class)
    val submitter: String? = null,
    @Serializable(with = OptionalStringWireSerializer::class)
    val message: String? = null,
) : DomainEvent {
    override val kind: String get() = "InputAborted"
    override fun withSequence(sequence: Long): InputAborted = copy(sequence = sequence)
}

/** No answer was obtained: timed out, cancelled, or the question was unaskable. */
@Serializable
@SerialName("InputDenied")
data class InputDenied(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "InputDenied"
    override fun withSequence(sequence: Long): InputDenied = copy(sequence = sequence)
}
