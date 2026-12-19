package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The bounded regular-expression dialect and its full-match semantics.
 *
 * The rows are driven by the fixture file the product publishes for other runtimes, so this
 * test measures the same answers another client is asked to reproduce.
 */
class BoundedRegexTest {

    @Test
    fun `the dialect answers every published regex fixture the same way`() {
        val entries = fixtureDocument()["regex"] as JsonArray
        assertTrue(entries.isNotEmpty(), "the fixture carries no regex row")

        for (element in entries) {
            val row = element.jsonObject
            val pattern = row.string("pattern")
            val valid = row["valid"]!!.jsonPrimitive.boolean
            if (!valid) {
                assertNotNull(BoundedRegex.refusalOf(pattern), "the fixture refuses '$pattern' and the dialect accepted it")
                assertThrows(IllegalArgumentException::class.java, { BoundedRegex.matches(pattern, "a") })
                continue
            }
            assertNull(BoundedRegex.refusalOf(pattern), "the fixture accepts '$pattern': ${BoundedRegex.refusalOf(pattern)}")
            for (value in row.strings("accept")) {
                assertTrue(BoundedRegex.matches(pattern, value), "'$pattern' should accept '$value'")
            }
            for (value in row.strings("reject")) {
                assertFalse(BoundedRegex.matches(pattern, value), "'$pattern' should reject '$value'")
            }
        }
    }

    @Test
    fun `a pattern matches the whole value and never a substring of it`() {
        assertTrue(BoundedRegex.matches("abc", "abc"))
        assertFalse(BoundedRegex.matches("abc", "xabc"))
        assertFalse(BoundedRegex.matches("abc", "abcx"))
        assertFalse(BoundedRegex.matches("[a-z]+", "abc\n"))
        assertTrue(BoundedRegex.matches("a*", ""))
        assertTrue(BoundedRegex.matches("(a+)+", "aaaa"))
    }

    @Test
    fun `the anchored projection of a dialect pattern is a full match for a JSON Schema consumer`() {
        assertEquals("^(?:[a-z][a-z0-9-]*)\$", BoundedRegex.anchored("^[a-z][a-z0-9-]*\$"))
        assertEquals("^(?:[a-z]+)\$", BoundedRegex.anchored("[a-z]+"))
        assertEquals("^(?:)\$", BoundedRegex.anchored("^\$"))
    }

    @Test
    fun `an anchored projection of a pattern outside the dialect is refused`() {
        assertThrows(IllegalArgumentException::class.java, { BoundedRegex.anchored("(a)\\1") })
    }

    @Test
    fun `a pattern longer than the dialect limit is refused`() {
        val tooLong = "a".repeat(BoundedRegex.MAX_PATTERN_LENGTH + 1)
        assertNotNull(BoundedRegex.refusalOf(tooLong))
        assertNull(BoundedRegex.refusalOf("a".repeat(BoundedRegex.MAX_PATTERN_LENGTH)))
    }

    private fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

    private fun JsonObject.strings(key: String): List<String> =
        (this[key] as JsonArray).map { it.jsonPrimitive.content }

    companion object {
        fun fixtureDocument(): JsonObject {
            var candidate: Path? = Paths.get("").toAbsolutePath()
            while (candidate != null) {
                val file = candidate.resolve("contract/parameter-constraint-fixtures.json")
                if (Files.isRegularFile(file)) {
                    return Json.parseToJsonElement(Files.readString(file)).jsonObject
                }
                candidate = candidate.parent
            }
            error("the parameter constraint fixtures were not found from '${Paths.get("").toAbsolutePath()}'")
        }
    }
}
