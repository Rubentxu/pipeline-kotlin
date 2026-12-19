package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The declarative constraints value: empty, canonical and serialized. */
class ParameterConstraintsTest {

    @Test
    fun `the empty declaration states no constraint and answers the empty canonical text`() {
        assertTrue(ParameterConstraints.NONE.isEmpty)
        assertEquals("", ParameterConstraints.NONE.canonicalText())
        assertFalse(ParameterConstraints(pattern = "a").isEmpty)
    }

    @Test
    fun `two declarations that differ in any constraint have different canonical texts`() {
        val base = ParameterConstraints()
        val pairs = listOf(
            base to ParameterConstraints(pattern = "[a-z]+"),
            ParameterConstraints(minLength = 1) to ParameterConstraints(minLength = 2),
            ParameterConstraints(minLength = 1) to ParameterConstraints(maxLength = 1),
            ParameterConstraints(minimum = 0) to ParameterConstraints(minimum = 1),
            ParameterConstraints(maximum = 0) to ParameterConstraints(maximum = 1),
            ParameterConstraints(allowedValues = listOf("a,b")) to ParameterConstraints(allowedValues = listOf("a", "b")),
            ParameterConstraints(allowedValues = listOf("a", "b")) to ParameterConstraints(allowedValues = listOf("b", "a")),
            ParameterConstraints(format = ParameterFormat.DATE) to ParameterConstraints(format = ParameterFormat.UUID),
        )
        for ((left, right) in pairs) {
            assertNotEquals(left.canonicalText(), right.canonicalText(), "$left and $right share a canonical text")
        }
    }

    @Test
    fun `the serializer omits constraints when empty and names the enum field when present`() {
        val legacy = Json.parseToJsonElement(Json.encodeToString(ParameterSpec("target", "string"))).jsonObject
        assertEquals(setOf("name", "type"), legacy.keys)

        val constrained = ParameterSpec(
            name = "target",
            type = "string",
            constraints = ParameterConstraints(
                pattern = "[a-z]+",
                minLength = 1,
                maxLength = 10,
                minimum = 0,
                maximum = 9,
                allowedValues = listOf("a", "b"),
                format = ParameterFormat.UUID,
            ),
        )
        val document = Json.parseToJsonElement(Json.encodeToString(constrained)).jsonObject
        val constraints = (document["constraints"] as JsonObject).keys
        assertEquals(setOf("pattern", "minLength", "maxLength", "minimum", "maximum", "enum", "format"), constraints)
    }
}
