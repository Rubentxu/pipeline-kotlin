package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import java.time.Instant

/**
 * Sealed hierarchy of domain events emitted during a pipeline run.
*/
@Serializable
@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("kind")
sealed interface DomainEvent {
    val eventId: String
    val runId: String
    val sequence: Long
    val kind: String
    val occurredAt: Instant

    /**
     * The same event, carrying [sequence] as its own.
     *
     * ## Why the sequence is assigned and not declared
     *
     * The store owns the order of a run's events: it is the only authority that counts, and it
     * counts at the moment it admits the event. An event is immutable, so the assignment produces
     * a NEW event and the store keeps that one.
     *
     * ## Why this is a member and not a table
     *
     * The store used to hold one branch per kind of the hierarchy to do this copy, in each of its
     * two implementations: a hundred and fifty-two branches that all said the same thing, and a
     * new kind that did not compile until somebody remembered both. This is the ONE operation the
     * store needs from an event, and every kind says how it is done in its own file, next to the
     * shape it declares.
     */
    fun withSequence(sequence: Long): DomainEvent
}
