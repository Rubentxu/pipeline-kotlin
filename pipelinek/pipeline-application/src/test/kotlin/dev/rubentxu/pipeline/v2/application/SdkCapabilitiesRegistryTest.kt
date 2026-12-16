package dev.rubentxu.pipeline.v2.application

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The advertised capability catalogue, observed where it is declared.
 *
 * `pipeline capabilities` is how a machine finds out what this build can do, before it tries to
 * do it. That makes the catalogue a contract, and a contract nobody watches drifts: an id added
 * for a capability that was never delivered, an id dropped without anyone noticing, a state
 * changed to a value that means the opposite of what the reader assumes.
 *
 * This test pins the three things that can be checked without running anything:
 *
 *  - the catalogue is exactly the list below, id by id, with its state and its first publication;
 *  - no id is announced twice, because two entries with one id would leave the reader choosing;
 *  - every id and every version is well-formed, because a malformed id is one no consumer can
 *    match against;
 *  - every announced id is one the build delivers, OR one it deliberately announces as not
 *    delivered; an id announced before it is delivered has to be a deliberate act here rather than
 *    a silent lie in the table.
 *
 * What it cannot say is whether the product really delivers what it announces. That question has
 * an answer in the executable examples, and it is the reason the catalogue states, per state,
 * what "delivered" means.
 */
class SdkCapabilitiesRegistryTest {

    /** The catalogue as a consumer reads it: id, state, first publication. */
    private val expected = listOf(
        Triple("output.follow.v1", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.49.0-rc1"),
        Triple("output.follow.v2", SdkCapabilities.CapabilityStatus.PUBLISHED, "v0.62.0"),
        Triple("events.follow.v1", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.49.0-rc1"),
        Triple("events.follow.v2", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.62.0"),
        Triple("events.follow.v3", SdkCapabilities.CapabilityStatus.PUBLISHED, "v0.62.0"),
        Triple("runtime.inspect.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.50.0-rc1"),
        Triple("runtime.cancel.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.50.0-rc1"),
        Triple("runtime.recover.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.50.0-rc1"),
        Triple("output.read.digested.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.51.0-rc1"),
        Triple("output.pin.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.51.0-rc1"),
        Triple("output.refusal.retention.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.51.0-rc1"),
        Triple("runtime.structure.v1", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.53.0-rc1"),
        Triple("runtime.operation.v1", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.53.0-rc1"),
        Triple("runtime.eventshape.v1", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.54.0-rc1"),
        Triple("runtime.eventshape.v2", SdkCapabilities.CapabilityStatus.DEPRECATED, "v0.62.0"),
        Triple("events.stepoutcome.v1", SdkCapabilities.CapabilityStatus.PUBLISHED, "v0.62.0"),
        Triple("events.failurestage.v1", SdkCapabilities.CapabilityStatus.PUBLISHED, "v0.62.0"),
        Triple("events.stepoperation.v1", SdkCapabilities.CapabilityStatus.PUBLISHED, "v0.98.0"),
        Triple("artifact.capture.read.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.100.0"),
        Triple("workspace.file.materialize.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.103.0"),
        Triple("stash.generation.read.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.103.0"),
        Triple("stash.import.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.103.0"),
        Triple("tools.provider.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.105.0"),
        Triple("tools.provider.withoutcredentials.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.108.0"),
        Triple("tools.provider.acquirebudget.v1", SdkCapabilities.CapabilityStatus.EXPERIMENTAL, "v0.108.0"),
    )

    @Test
    @DisplayName("the advertised catalogue is exactly the published list")
    fun `the catalogue is the published list`() {
        val announced = SdkCapabilities.ALL.map { Triple(it.id, it.status, it.firstPublished) }

        assertEquals(expected, announced)
    }

    @Test
    @DisplayName("no id is announced twice")
    fun `no id is announced twice`() {
        val ids = SdkCapabilities.ALL.map { it.id }

        assertEquals(ids.size, ids.distinct().size, "the catalogue announces an id more than once")
    }

    @Test
    @DisplayName("every id names a domain, a capability and a version")
    fun `every id is well formed`() {
        val shape = Regex("^[a-z][a-z0-9]*(\\.[a-z0-9]+)+\\.v[0-9]+$")

        for (entry in SdkCapabilities.ALL) {
            assertTrue(shape.matches(entry.id), "malformed capability id: ${entry.id}")
        }
    }

    @Test
    @DisplayName("every first publication is a version")
    fun `every first publication is a version`() {
        val shape = Regex("^v[0-9]+\\.[0-9]+\\.[0-9]+(-rc[0-9]+)?$")

        for (entry in SdkCapabilities.ALL) {
            assertTrue(shape.matches(entry.firstPublished), "malformed first publication: ${entry.firstPublished}")
        }
    }

    @Test
    @DisplayName("an id this build does not deliver is announced as deprecated, and only those")
    fun `an undelivered id is announced as deprecated`() {
        val deprecated = SdkCapabilities.ALL.filter { it.status == SdkCapabilities.CapabilityStatus.DEPRECATED }
            .map { it.id }

        assertEquals(
            listOf(
                "output.follow.v1",
                "events.follow.v1",
                "events.follow.v2",
                "runtime.structure.v1",
                "runtime.operation.v1",
                "runtime.eventshape.v1",
                "runtime.eventshape.v2",
            ),
            deprecated,
            "the ids this build announces but does NOT deliver are exactly the ones a consumer " +
                "must not build on; anything else here is either an id the build stopped " +
                "delivering without saying so, or an announced-but-not-delivered id added " +
                "without deciding it here",
        )
    }

    @Test
    @DisplayName("the step verdict is delivered under the id this build announces")
    fun `the step verdict is delivered under the announced id`() {
        val announced = SdkCapabilities.ALL.map { it.id }

        assertTrue(
            announced.contains("events.stepoutcome.v1"),
            "the build publishes the step's verdict in the event that ends the step, so it must " +
                "announce the id that names it",
        )
        assertTrue(
            SdkCapabilities.ALL.none {
                it.id.startsWith("events.stepoutcome.") && it.status == SdkCapabilities.CapabilityStatus.PUBLISHED &&
                    it.id != "events.stepoutcome.v1"
            },
            "only the id this build delivers may claim to be delivered; two ids for one " +
                "vocabulary leave the consumer choosing between them",
        )
        assertEquals(
            SdkCapabilities.CapabilityStatus.DEPRECATED,
            SdkCapabilities.ALL.single { it.id == "runtime.eventshape.v2" }.status,
            "the typed shape this id named is gone: its only composer was an internal adapter " +
                "that took the read port as an optional parameter defaulting to null, and the " +
                "whole plane went with it. The id stays announced so a consumer that negotiated " +
                "it can see that this build does not serve it, instead of finding it PUBLISHED " +
                "and then a missing class at runtime. The verdict it promised is delivered by " +
                "events.stepoutcome.v1, in the raw event lane",
        )
    }

    @Test
    @DisplayName("the failure's stage is delivered under the id this build announces")
    fun `the failure's stage is delivered under the announced id`() {
        val announced = SdkCapabilities.ALL.map { it.id }

        assertTrue(
            announced.contains("events.failurestage.v1"),
            "the build publishes the stage a failure belongs to in the failure event itself, so it " +
                "must announce the id that names it",
        )
        assertTrue(
            SdkCapabilities.ALL.none {
                it.id.startsWith("events.failurestage.") && it.status == SdkCapabilities.CapabilityStatus.PUBLISHED &&
                    it.id != "events.failurestage.v1"
            },
            "only the id this build delivers may claim to be delivered; two ids for one " +
                "vocabulary leave the consumer choosing between them",
        )
    }

    @Test
    @DisplayName("the step's operation is delivered under the id this build announces")
    fun `the step's operation is delivered under the announced id`() {
        val announced = SdkCapabilities.ALL.map { it.id }

        assertTrue(
            announced.contains("events.stepoperation.v1"),
            "the build publishes the operation a step runs as in the step's own events, so it " +
                "must announce the id that names it",
        )
        assertTrue(
            SdkCapabilities.ALL.none {
                it.id.startsWith("events.stepoperation.") && it.status == SdkCapabilities.CapabilityStatus.PUBLISHED &&
                    it.id != "events.stepoperation.v1"
            },
            "only the id this build delivers may claim to be delivered; two ids for one " +
                "vocabulary leave the consumer choosing between them",
        )
    }

    @Test
    @DisplayName("each follow vocabulary is delivered under exactly one id")
    fun `each follow vocabulary is delivered under one id`() {        val announced = SdkCapabilities.ALL.map { it.id }
        val delivered = mapOf(
            "events.follow." to "events.follow.v3",
            "output.follow." to "output.follow.v2",
        )

        assertTrue(
            announced.contains("events.follow.v3"),
            "the build delivers the follow refusal vocabulary with no unreachable case left in it, " +
                "so it must announce the id that names it",
        )
        assertTrue(
            announced.contains("output.follow.v2"),
            "the output plane's refusal vocabulary lost the cases the product cannot report, so it " +
                "must announce the id that names it",
        )
        for ((family, id) in delivered) {
            assertTrue(
                SdkCapabilities.ALL.none {
                    it.id.startsWith(family) &&
                        it.status == SdkCapabilities.CapabilityStatus.PUBLISHED &&
                        it.id != id
                },
                "only $id may claim to be delivered; two ids for one vocabulary leave the consumer " +
                    "choosing between them",
            )
        }
    }

    @Test
    @DisplayName("the published status vocabulary is spelled in one language")
    fun `the published status vocabulary is spelled in one language`() {
        val published = MainCapabilitiesCli.document()["capabilities"]!!
            .jsonArray
            .map { it.jsonObject["status"]!!.jsonPrimitive.content }
            .toSet()

        assertEquals(
            setOf("PUBLISHED", "EXPERIMENTAL", "DEPRECATED"),
            published,
            "the catalogue is a machine vocabulary: a consumer reads the status by VALUE, so every " +
                "value of it is spelled the same way. A vocabulary with one value spelled in " +
                "another language is read as a value the consumer does not know, and the ids " +
                "spelled that way were exactly the ones the build delivers",
        )
    }

    @Test
    @DisplayName("the document announces the version of the vocabulary it publishes")
    fun `the document announces the version of the vocabulary it publishes`() {
        assertEquals(
            "pipelinek.capabilities/2",
            MainCapabilitiesCli.document()["schema"]!!.jsonPrimitive.content,
            "the schema field is how a consumer learns that the vocabulary moved: a consumer " +
                "pinned to the previous version has to be able to see that the value it reads " +
                "changed, instead of silently failing to recognise the capabilities this build " +
                "delivers",
        )
    }
}
