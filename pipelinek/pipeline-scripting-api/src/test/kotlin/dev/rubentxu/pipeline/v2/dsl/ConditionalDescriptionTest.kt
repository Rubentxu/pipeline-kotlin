package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The projection of the conditional semantics to JSON Schema 2020-12.
 *
 * ## The guarantee under trial
 *
 * The projection carries what the standard vocabulary CAN carry and declares what it cannot.
 * A condition that relates a parameter with a constant is carried with `if`/`then`; a
 * condition that relates two parameters, an ordering between two texts, and a condition that
 * reads a parameter with a declared default are NOT carried, because the standard vocabulary
 * would then promise a validation the engine does not apply. Those travel under the product
 * keyword, which states the rule the engine applies.
 */
class ConditionalDescriptionTest {

    @Test
    fun `a condition the standard vocabulary can carry is projected with if and then`() {
        val declaration = listOf(
            spec("mode"),
            spec(
                "token",
                required = true,
                requiredIf = comparison(
                    ParameterOperand.Field("mode"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("secure"),
                ),
            ),
        )

        val description = ParameterDescription.of(declaration)

        val allOf = description["allOf"] as JsonArray
        assertEquals(1, allOf.size, "the obligation is carried by one conditional rule")
        val rule = allOf[0] as JsonObject
        val condition = rule["if"] as JsonObject
        val properties = condition["properties"] as JsonObject
        assertEquals(
            "secure",
            (properties["mode"] as JsonObject)["const"]?.jsonPrimitive?.content,
            "the condition is carried as the constant the parameter is compared with",
        )
        assertEquals(
            listOf("mode"),
            (condition["required"] as JsonArray).map { it.jsonPrimitive.content },
            "the parameter the condition reads has to be there for the condition to hold",
        )
        val then = rule["then"] as JsonObject
        assertEquals(
            listOf("token"),
            (then["required"] as JsonArray).map { it.jsonPrimitive.content },
            "the obligation is carried as the required keyword",
        )
    }

    @Test
    fun `a comparison between two parameters is declared and not projected`() {
        val declaration = listOf(
            spec("left"),
            spec("right"),
            spec(
                "token",
                required = true,
                requiredIf = comparison(
                    ParameterOperand.Field("left"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Field("right"),
                ),
            ),
        )

        val description = ParameterDescription.of(declaration)

        assertNull(
            description["allOf"],
            "JSON Schema relates a property with a constant and not with another property",
        )
        val declared = description["x-pipelinek-conditional"] as JsonObject
        assertEquals(
            "effective-values",
            declared["evaluatedOver"]?.jsonPrimitive?.content,
            "the rule the engine applies is stated where the conditionality travels",
        )
        val parameters = declared["parameters"] as JsonArray
        val token = parameters[0] as JsonObject
        assertEquals("token", token["name"]?.jsonPrimitive?.content)
        assertNotNull(token["requiredIf"], "the condition the standard vocabulary cannot carry is declared")
    }

    @Test
    fun `a condition that reads a parameter with a default is declared and not projected`() {
        val declaration = listOf(
            spec("mode", defaultValue = ParameterDefault.Text("fast")),
            spec("token", required = true, requiredIf = comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("secure"),
            )),
        )

        val description = ParameterDescription.of(declaration)

        assertNull(
            description["allOf"],
            "the engine evaluates over the effective values and a validator sees the submission",
        )
        assertNotNull(description["x-pipelinek-conditional"])
    }

    @Test
    fun `a parameter that is not part of the run while its condition fails is projected with else`() {
        val declaration = listOf(
            spec("mode"),
            spec(
                "token",
                required = false,
                activeIf = comparison(
                    ParameterOperand.Field("mode"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("secure"),
                ),
            ),
        )

        val description = ParameterDescription.of(declaration)

        val rule = (description["allOf"] as JsonArray)[0] as JsonObject
        val otherwise = rule["else"] as JsonObject
        val not = otherwise["not"] as JsonObject
        assertEquals(
            listOf("token"),
            (not["required"] as JsonArray).map { it.jsonPrimitive.content },
            "a parameter that is not part of the run may not be delivered",
        )
        assertNull(rule["then"], "the parameter is not required while it is part of the run")
    }

    @Test
    fun `the required array holds the obligations that hold always`() {
        val declaration = listOf(
            spec("always", required = true),
            spec(
                "token",
                required = true,
                requiredIf = comparison(
                    ParameterOperand.Field("always"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("x"),
                ),
            ),
        )

        val description = ParameterDescription.of(declaration)

        assertEquals(
            listOf("always"),
            (description["required"] as JsonArray).map { it.jsonPrimitive.content },
            "a conditional obligation is not an unconditional one",
        )
    }

    @Test
    fun `the description refuses a declaration a run refuses`() {
        val declaration = listOf(
            spec("token", required = false, requiredIf = comparison(
                ParameterOperand.Field("missing"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("x"),
            )),
        )

        val thrown = runCatching { ParameterDescription.of(declaration) }.exceptionOrNull()

        assertNotNull(thrown, "a declaration the engine refuses was projected")
        assertTrue(
            thrown!!.message.orEmpty().contains("the-condition-references-an-undeclared-parameter"),
            "the projection names the reason: ${thrown.message}",
        )
    }

    private fun spec(
        name: String,
        required: Boolean = false,
        defaultValue: ParameterDefault = ParameterDefault.Absent,
        requiredIf: ParameterCondition? = null,
        activeIf: ParameterCondition? = null,
    ): ParameterSpec = ParameterSpec(
        name = name,
        type = RunInputs.TYPE_STRING,
        defaultValue = defaultValue,
        required = required,
        requiredIf = requiredIf,
        activeIf = activeIf,
    )

    private fun comparison(
        left: ParameterOperand,
        operator: ParameterOperator,
        right: ParameterOperand,
    ): ParameterCondition = ParameterCondition.Comparison(left, operator, right)
}
