package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The bounded named formats the product validates and projects. */
class ParameterFormatTest {

    @Test
    fun `every published format fixture is answered the same way`() {
        val entries = BoundedRegexTest.fixtureDocument()["formats"] as JsonArray
        assertTrue(entries.isNotEmpty(), "the fixture carries no format row")

        for (element in entries) {
            val row = element.jsonObject
            val name = row["format"]!!.jsonPrimitive.content
            val format = ParameterFormat.entries.singleOrNull { it.wireName == name }
                ?: error("the fixture names the format '$name', which this build does not publish")
            for (value in (row["accept"] as JsonArray).map { it.jsonPrimitive.content }) {
                assertTrue(format.accepts(value), "'$name' should accept '$value'")
            }
            for (value in (row["reject"] as JsonArray).map { it.jsonPrimitive.content }) {
                assertFalse(format.accepts(value), "'$name' should reject '$value'")
            }
        }
    }

    @Test
    fun `an empty text never satisfies a format`() {
        for (format in ParameterFormat.entries) {
            assertFalse(format.accepts(""), "'$format' accepted the empty text")
        }
    }
}
