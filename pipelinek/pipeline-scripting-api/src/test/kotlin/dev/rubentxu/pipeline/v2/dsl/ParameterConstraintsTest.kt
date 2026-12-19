package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterFormat
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The declarative constraints of a parameter: declaration, value, default and projection.
 *
 * The fixture rows are the ones the product publishes for other runtimes, so the answers this
 * test measures are the answers a foreign client is asked to reproduce.
 */
class ParameterConstraintsTest {

    @Test
    fun `every published constraint value fixture is answered the same way`() {
        val rows = fixtureDocument()["constraintValues"] as JsonArray
        assertTrue(rows.isNotEmpty(), "the fixture carries no constraint value row")

        for (element in rows) {
            val row = element.jsonObject
            val fixture = row["name"]!!.jsonPrimitive.content
            val spec = ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                required = false,
                constraints = constraintsOf(row["constraints"]!!.jsonObject),
            )
            for (value in row.strings("accept")) {
                assertInstanceOf(
                    RunInputsOutcome.Accepted::class.java,
                    RunInputs.of(listOf(spec), mapOf("target" to value)),
                    "the fixture '$fixture' should accept '$value'",
                )
            }
            for (value in row.strings("reject")) {
                val refused = assertInstanceOf(
                    RunInputsOutcome.Refused::class.java,
                    RunInputs.of(listOf(spec), mapOf("target" to value)),
                    "the fixture '$fixture' should reject '$value'",
                )
                assertEquals("the-parameter-value-breaks-a-constraint", refused.refusal.reason, fixture)
                assertInstanceOf(RunInputsRefusal.TheValueBreaksAConstraint::class.java, refused.refusal)
            }
        }
    }

    @Test
    fun `every published invalid declaration fixture is refused with the constraint named`() {
        val rows = fixtureDocument()["invalidDeclarations"] as JsonArray
        assertTrue(rows.isNotEmpty(), "the fixture carries no invalid declaration row")

        for (element in rows) {
            val row = element.jsonObject
            val fixture = row["name"]!!.jsonPrimitive.content
            val spec = ParameterSpec(
                name = "target",
                type = row["type"]!!.jsonPrimitive.content,
                required = false,
                constraints = constraintsOf(row["constraints"]!!.jsonObject),
            )
            val refusal = RunInputs.declarationRefusal(listOf(spec))
            assertNotNull(refusal, "the fixture '$fixture' was accepted as a declaration")
            assertEquals("the-parameter-constraint-is-not-legal", refusal!!.reason, fixture)
            val illegal = assertInstanceOf(RunInputsRefusal.TheConstraintIsNotLegal::class.java, refusal)
            assertEquals("target", illegal.parameter)
            assertTrue(illegal.constraint.isNotBlank(), "the refusal names the constraint family")
        }
    }

    @Test
    fun `a value that fits the type and breaks a constraint answers with the structured rule`() {
        val cases = listOf(
            ValueCase(ParameterConstraints(pattern = "[a-z]+"), "A", "pattern", "a full match of '[a-z]+'"),
            ValueCase(ParameterConstraints(minLength = 3), "ab", "minLength", "at least 3 characters"),
            ValueCase(ParameterConstraints(maxLength = 2), "abc", "maxLength", "at most 2 characters"),
            ValueCase(
                ParameterConstraints(minimum = 5, maximum = 10),
                "4",
                "range",
                "a base-ten integer between 5 and 10",
            ),
            ValueCase(
                ParameterConstraints(minimum = 5, maximum = 10),
                "12.5",
                "range",
                "a base-ten integer between 5 and 10",
            ),
            ValueCase(
                ParameterConstraints(allowedValues = listOf("fast", "safe")),
                "slow",
                "enum",
                "one of [fast, safe]",
            ),
            ValueCase(ParameterConstraints(format = ParameterFormat.UUID), "not-a-uuid", "format", "uuid"),
        )

        for (case in cases) {
            val spec = ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                required = false,
                constraints = case.constraints,
            )
            val refused = assertInstanceOf(
                RunInputsOutcome.Refused::class.java,
                RunInputs.of(listOf(spec), mapOf("target" to case.value)),
            )
            assertEquals("the-parameter-value-breaks-a-constraint", refused.refusal.reason)
            val violation = assertInstanceOf(RunInputsRefusal.TheValueBreaksAConstraint::class.java, refused.refusal)
            assertEquals("target", violation.parameter)
            assertEquals(case.constraint, violation.constraint)
            assertEquals(case.expected, violation.expected)
            assertFalse(
                violation.detail.contains(case.value),
                "the refusal echoed the value: '${violation.detail}'",
            )
        }
    }

    @Test
    fun `the type check wins before the constraints and the pattern wins before the closed set`() {
        val choice = ParameterSpec(
            name = "mode",
            type = RunInputs.TYPE_CHOICE,
            choices = listOf("fast", "safe"),
            required = false,
            constraints = ParameterConstraints(pattern = "[a-z]+"),
        )
        val wrongType = assertInstanceOf(
            RunInputsOutcome.Refused::class.java,
            RunInputs.of(listOf(choice), mapOf("mode" to "FAST")),
        )
        assertEquals("the-parameter-has-the-wrong-type", wrongType.refusal.reason)

        val twice = ParameterSpec(
            name = "target",
            type = RunInputs.TYPE_STRING,
            required = false,
            constraints = ParameterConstraints(pattern = "[a-z]+", allowedValues = listOf("ok")),
        )
        val refused = assertInstanceOf(
            RunInputsOutcome.Refused::class.java,
            RunInputs.of(listOf(twice), mapOf("target" to "ZZ")),
        )
        val violation = assertInstanceOf(RunInputsRefusal.TheValueBreaksAConstraint::class.java, refused.refusal)
        assertEquals("pattern", violation.constraint)
    }

    @Test
    fun `a default that breaks a constraint is a defect of the declaration`() {
        val cases = listOf(
            ValueCase(ParameterConstraints(pattern = "[a-z]+"), "BAD", "pattern", "a full match of '[a-z]+'"),
            ValueCase(ParameterConstraints(minLength = 3), "ab", "minLength", "at least 3 characters"),
            ValueCase(ParameterConstraints(maxLength = 2), "abc", "maxLength", "at most 2 characters"),
            ValueCase(
                ParameterConstraints(minimum = 5, maximum = 10),
                "4",
                "range",
                "a base-ten integer between 5 and 10",
            ),
            ValueCase(
                ParameterConstraints(allowedValues = listOf("fast", "safe")),
                "slow",
                "enum",
                "one of [fast, safe]",
            ),
            ValueCase(ParameterConstraints(format = ParameterFormat.UUID), "not-a-uuid", "format", "uuid"),
        )

        for (case in cases) {
            val spec = ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                defaultValue = ParameterDefault.Text(case.value),
                required = false,
                constraints = case.constraints,
            )
            val refusal = RunInputs.declarationRefusal(listOf(spec))
            assertNotNull(refusal, "the default '${case.value}' was accepted")
            assertEquals("the-parameter-default-breaks-a-constraint", refusal!!.reason)
            val violation = assertInstanceOf(RunInputsRefusal.TheDefaultBreaksAConstraint::class.java, refusal)
            assertEquals("target", violation.parameter)
            assertEquals(case.constraint, violation.constraint)
            assertEquals(case.expected, violation.expected)

            val refused = assertInstanceOf(
                RunInputsOutcome.Refused::class.java,
                RunInputs.of(listOf(spec), emptyMap()),
            )
            assertEquals("the-parameter-default-breaks-a-constraint", refused.refusal.reason)
        }
    }

    @Test
    fun `a default that satisfies its constraints is a default`() {
        val spec = ParameterSpec(
            name = "target",
            type = RunInputs.TYPE_STRING,
            defaultValue = ParameterDefault.Text("good"),
            required = false,
            constraints = ParameterConstraints(pattern = "[a-z]+", minLength = 2, maxLength = 8),
        )

        assertNull(RunInputs.declarationRefusal(listOf(spec)))
        val accepted = assertInstanceOf(
            RunInputsOutcome.Accepted::class.java,
            RunInputs.of(listOf(spec), emptyMap()),
        )
        assertEquals("good", accepted.inputs.values["target"])
    }

    @Test
    fun `a constraint that does not apply to the type or contradicts itself is refused`() {
        val cases = listOf(
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(minLength = 4, maxLength = 2),
            ) to "minLength",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(pattern = "(a)\\1"),
            ) to "pattern",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(allowedValues = emptyList()),
            ) to "enum",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(allowedValues = listOf("a", " ")),
            ) to "enum",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(minimum = 9, maximum = 2),
            ) to "range",
            ParameterSpec(
                name = "dryRun",
                type = RunInputs.TYPE_BOOLEAN,
                constraints = ParameterConstraints(pattern = "true"),
            ) to "pattern",
            ParameterSpec(
                name = "mode",
                type = RunInputs.TYPE_CHOICE,
                choices = listOf("a", "b"),
                constraints = ParameterConstraints(allowedValues = listOf("a")),
            ) to "enum",
            ParameterSpec(
                name = "mode",
                type = RunInputs.TYPE_CHOICE,
                choices = listOf("a", "b"),
                constraints = ParameterConstraints(minimum = 0),
            ) to "range",
        )

        for ((spec, constraint) in cases) {
            val refusal = RunInputs.declarationRefusal(listOf(spec))
            assertNotNull(refusal, "the declaration of '${spec.name}' was accepted")
            assertEquals("the-parameter-constraint-is-not-legal", refusal!!.reason)
            val illegal = assertInstanceOf(RunInputsRefusal.TheConstraintIsNotLegal::class.java, refusal)
            assertEquals(constraint, illegal.constraint)
            assertEquals(spec.name, illegal.parameter)
        }
    }

    @Test
    fun `the canonical text of a request tells declarations with different constraints apart`() {
        val plain = listOf(ParameterSpec(name = "target", type = RunInputs.TYPE_STRING, required = false))
        val pattern = listOf(
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                required = false,
                constraints = ParameterConstraints(pattern = "[a-z]+"),
            ),
        )
        val length = listOf(
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                required = false,
                constraints = ParameterConstraints(minLength = 1),
            ),
        )

        val plainText = RunInputs.canonicalText(plain, emptyMap())
        val patternText = RunInputs.canonicalText(pattern, emptyMap())
        val lengthText = RunInputs.canonicalText(length, emptyMap())
        assertNotEquals(plainText, patternText)
        assertNotEquals(patternText, lengthText)
        assertNotEquals(
            RunInputs.canonicalText(pattern, mapOf("target" to "a")),
            RunInputs.canonicalText(pattern, mapOf("target" to "b")),
        )
    }

    @Test
    fun `the DSL builds constraints as data and the description projects them`() {
        val spec = pipeline {
            parameters {
                string("SERVICE", defaultValue = "api", required = false) {
                    pattern("^[a-z][a-z0-9-]*\$")
                    length(min = 3, max = 20)
                    allowed("api", "web")
                }
                string("PORT", required = false) {
                    range(min = 0, max = 99)
                    format(ParameterFormat.EMAIL)
                }
                choice("mode", listOf("fast", "safe")) {
                    length(max = 4)
                }
                string("plain")
            }
        }

        assertEquals(
            ParameterConstraints(
                pattern = "^[a-z][a-z0-9-]*\$",
                minLength = 3,
                maxLength = 20,
                allowedValues = listOf("api", "web"),
            ),
            spec.parameters[0].constraints,
        )
        assertEquals(
            ParameterConstraints(
                minimum = 0,
                maximum = 99,
                format = ParameterFormat.EMAIL,
            ),
            spec.parameters[1].constraints,
        )

        val description = ParameterDescription.of(spec.parameters)
        val properties = description["properties"] as JsonObject
        val service = properties["SERVICE"] as JsonObject
        assertEquals("^(?:[a-z][a-z0-9-]*)\$", service.string("pattern"))
        assertEquals(3, service.number("minLength"))
        assertEquals(20, service.number("maxLength"))
        assertNull(service["x-pipelinek-constraints"], "a standard keyword alone needs no product keyword")
        assertEquals(listOf("api", "web"), strings(service["enum"]))
        assertEquals("api", service.string("default"))

        val port = properties["PORT"] as JsonObject
        assertNull(port["minimum"], "a JSON Schema numeric bound on a text is ignored")
        assertNull(port["maximum"], "a JSON Schema numeric bound on a text is ignored")
        assertNull(port["format"], "a JSON Schema format is an annotation unless asserted")
        val declared = port["x-pipelinek-constraints"] as JsonObject
        assertEquals(0, declared.number("minimum"))
        assertEquals(99, declared.number("maximum"))
        assertEquals("email", declared.string("format"))

        val mode = properties["mode"] as JsonObject
        assertEquals(listOf("fast", "safe"), strings(mode["enum"]))
        assertEquals(4, mode.number("maxLength"))
        assertNull(mode["minLength"])
        assertNull(mode["x-pipelinek-constraints"])

        val plain = properties["plain"] as JsonObject
        assertEquals(setOf("type"), plain.keys)
    }

    @Test
    fun `the description refuses a declaration a run refuses`() {
        // The engine refuses these declarations when a run starts, judged by
        // RunInputs.declarationRefusal; a projection that returned a schema for them would
        // describe a form whose every submission is refused.
        val cases = listOf(
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(pattern = "(a)\\1"),
            ) to "the-parameter-constraint-is-not-legal",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(minLength = 4, maxLength = 2),
            ) to "the-parameter-constraint-is-not-legal",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                constraints = ParameterConstraints(allowedValues = emptyList()),
            ) to "the-parameter-constraint-is-not-legal",
            ParameterSpec(
                name = "target",
                type = RunInputs.TYPE_STRING,
                defaultValue = ParameterDefault.Text("BAD"),
                constraints = ParameterConstraints(pattern = "[a-z]+"),
            ) to "the-parameter-default-breaks-a-constraint",
        )

        for ((spec, reason) in cases) {
            val declaration = listOf(spec)
            assertEquals(reason, RunInputs.declarationRefusal(declaration)?.reason, "the engine accepted $spec")
            val refused = assertInstanceOf(
                RunInputsOutcome.Refused::class.java,
                RunInputs.of(declaration, emptyMap()),
                "a run accepted $spec",
            )
            assertEquals(reason, refused.refusal.reason)
            val thrown = assertThrows(IllegalArgumentException::class.java) {
                ParameterDescription.of(declaration)
            }
            assertTrue(
                thrown.message.orEmpty().contains(reason),
                "the projection did not name the reason code: ${thrown.message}",
            )
        }
    }

    private data class ValueCase(
        val constraints: ParameterConstraints,
        val value: String,
        val constraint: String,
        val expected: String,
    )

    private fun JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content

    private fun JsonObject.number(key: String): Int? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toInt()

    private fun strings(element: Any?): List<String> =
        (element as JsonArray).map { it.jsonPrimitive.content }

    private fun JsonObject.strings(key: String): List<String> = strings(this[key])

    private fun constraintsOf(element: JsonObject): ParameterConstraints {
        val format = element["format"]?.jsonPrimitive?.content
        return ParameterConstraints(
            pattern = element["pattern"]?.jsonPrimitive?.content,
            minLength = element["minLength"]?.jsonPrimitive?.content?.toInt(),
            maxLength = element["maxLength"]?.jsonPrimitive?.content?.toInt(),
            minimum = element["minimum"]?.jsonPrimitive?.content?.toLong(),
            maximum = element["maximum"]?.jsonPrimitive?.content?.toLong(),
            allowedValues = (element["enum"] as? JsonArray)?.map { it.jsonPrimitive.content },
            format = format?.let { name -> ParameterFormat.entries.single { it.wireName == name } },
        )
    }

    private companion object {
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
