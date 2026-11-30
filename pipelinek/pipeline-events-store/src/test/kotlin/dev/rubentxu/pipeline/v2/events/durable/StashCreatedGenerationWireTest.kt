package dev.rubentxu.pipeline.v2.events.durable

import dev.rubentxu.pipeline.v2.events.StashCreated
import dev.rubentxu.pipeline.v2.events.StashedEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * The wire law of the generation a stash event states.
 *
 * - A row written before the field existed carries no generation and reads back as a stash
 *   that states none, with every other field intact: absence is read as absence, not as `1`.
 * - An event that states no generation travels without the key, the row it always was.
 * - An event that states one carries it under its name and reads it back.
 */
class StashCreatedGenerationWireTest {

    private val digest = "a".repeat(64)

    private fun created(generation: Int?) = StashCreated(
        eventId = "e-1",
        runId = "run-1",
        sequence = 4L,
        occurredAt = Instant.parse("2026-01-01T00:00:00Z"),
        stageName = "build",
        name = "bundle",
        files = listOf(StashedEntry("out/app.jar", digest, 42L)),
        generation = generation,
    )

    @Test
    fun `a row written before the generation existed reads as a stash that states none`() {
        val legacy =
            """{"eventId":"e-1","runId":"run-1","sequence":4,"kind":"StashCreated",""" +
                """"occurredAt":"2026-01-01T00:00:00Z","stageName":"build","name":"bundle",""" +
                """"files":[{"relPath":"out/app.jar","sha256":"$digest","sizeBytes":42}]}"""

        val decoded = JsonEventLog.decode("[$legacy]").single() as StashCreated

        assertNull(decoded.generation, "an absent generation is read as absent")
        assertEquals(created(null), decoded, "every field the row carried survives")
    }

    @Test
    fun `an event that states no generation travels without the key`() {
        val encoded = JsonEventLog.encodeOne(created(null))

        assertFalse(encoded.contains("\"generation\""), "no placeholder stands for an absent generation: $encoded")
        assertEquals(created(null), JsonEventLog.decode("[$encoded]").single())
    }

    @Test
    fun `a stated generation travels under its name and reads back`() {
        val encoded = JsonEventLog.encodeOne(created(3))

        assertTrue(encoded.contains("\"generation\":3"), "the wire carries the generation: $encoded")
        assertEquals(created(3), JsonEventLog.decode("[$encoded]").single())
    }
}
