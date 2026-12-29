package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * The wire contract every event family shares: the discriminator names the
 * kind, decoding the encoded row returns the same event, and re-sequencing
 * returns the same kind carrying the new sequence and nothing else changed.
 * The JSON configuration mirrors the durable codec, so the row a consumer
 * reads back is the row this test encodes.
 */
@OptIn(ExperimentalSerializationApi::class)
class DomainEventRoundTripTest {

    private val json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
    }

    private val at: Instant = Instant.parse("2026-01-01T00:00:00Z")

    private fun roundTrip(event: DomainEvent): DomainEvent {
        val encoded = json.encodeToString(DomainEvent.serializer(), event)
        assertTrue(encoded.contains("\"kind\":\"${event.kind}\""), "the discriminator names the kind: $encoded")
        return json.decodeFromString(DomainEvent.serializer(), encoded)
    }

    @Test
    fun `a run lifecycle event round-trips and re-sequencing keeps its kind`() {
        val started = RunStarted(
            eventId = "event-1",
            runId = "run-1",
            sequence = 0L,
            occurredAt = at,
            scriptPath = "pipeline.kts",
        )

        assertEquals(started, roundTrip(started))

        val resequenced = started.withSequence(9L)
        assertEquals(RunStarted::class, resequenced::class)
        assertEquals(9L, resequenced.sequence)
        assertEquals("pipeline.kts", (resequenced as RunStarted).scriptPath)
        assertEquals(0L, started.sequence, "the original event is unchanged")
    }

    @Test
    fun `a step verdict round-trips with and without an outcome`() {
        val decided = StepFinished(
            eventId = "event-2",
            runId = "run-1",
            sequence = 3L,
            occurredAt = at,
            stageIndex = 1,
            stepIndex = 2,
            stepName = "compile",
            stepType = "sh",
            outcome = "success",
        )
        val undecided = decided.copy(outcome = null)

        assertEquals(decided, roundTrip(decided))
        assertEquals(undecided, roundTrip(undecided))

        assertEquals("success", (decided.withSequence(4L) as StepFinished).outcome)
        assertNull((undecided.withSequence(4L) as StepFinished).outcome)
    }

    @Test
    fun `an archived artifact keeps its publication through the legacy five-field copy`() {
        val entry = ArtifactEntry(
            runId = "run-1",
            stageName = "build",
            relPath = "build/app.jar",
            sha256 = "0".repeat(64),
            size = 42L,
            archivedAt = at,
        )
        val publication = ArtifactPublication(
            version = 1,
            publicationId = "publication-1",
            classification = "artifact",
        )

        // The five-argument constructor is the shape consumers compiled before
        // publication metadata existed; it states an absent publication.
        val legacy = ArtifactArchived(
            eventId = "event-3",
            runId = "run-1",
            sequence = 5L,
            occurredAt = at,
            files = listOf(entry),
        )
        assertNull(legacy.publication)
        assertEquals(legacy, roundTrip(legacy))

        val published = legacy.copy(publication = publication)
        assertEquals(published, roundTrip(published))

        val legacyCopy = published.copy(
            eventId = "event-3",
            runId = "run-1",
            sequence = 5L,
            occurredAt = at,
            files = listOf(entry),
        )
        assertEquals(publication, legacyCopy.publication, "the legacy copy preserves the publication it does not name")
    }

    @Test
    fun `a stored row decodes by its discriminator alone`() {
        val stored = """{"eventId":"event-4","runId":"run-1","sequence":7,""" +
            """"kind":"StageFinished","occurredAt":"2026-01-01T00:00:00Z",""" +
            """"stageIndex":2,"stageName":"test","outcome":"success"}"""

        val decoded = json.decodeFromString(DomainEvent.serializer(), stored)

        val finished = decoded as StageFinished
        assertEquals("StageFinished", finished.kind)
        assertEquals(7L, finished.sequence)
        assertEquals("test", finished.stageName)
        assertEquals("success", finished.outcome)
    }
}
