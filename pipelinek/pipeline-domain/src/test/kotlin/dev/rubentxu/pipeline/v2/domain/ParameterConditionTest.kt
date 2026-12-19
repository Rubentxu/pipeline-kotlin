package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The expression of a condition: the shape it travels in and the text that names it.
 *
 * ## The guarantee under trial
 *
 * The condition is DATA: it is serialized and read back without losing anything, and the text
 * that names a declaration by digest tells two conditions that differ in anything apart.
 */
class ParameterConditionTest {

    @Test
    fun `every shape of the expression survives the round trip`() {
        val conditions = listOf(
            ParameterCondition.Comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("fast"),
            ),
            ParameterCondition.Comparison(
                ParameterOperand.Literal("1"),
                ParameterOperator.GREATER_THAN,
                ParameterOperand.Field("size"),
            ),
            ParameterCondition.All(
                listOf(
                    ParameterCondition.Comparison(
                        ParameterOperand.Field("a"),
                        ParameterOperator.NOT_EQUALS,
                        ParameterOperand.Literal("b"),
                    ),
                    ParameterCondition.Not(
                        ParameterCondition.Comparison(
                            ParameterOperand.Field("c"),
                            ParameterOperator.EQUALS,
                            ParameterOperand.Literal("d"),
                        ),
                    ),
                ),
            ),
            ParameterCondition.Any(emptyList()),
        )

        for (condition in conditions) {
            val text = Json.encodeToString(ParameterCondition.serializer(), condition)
            val read = Json.decodeFromString(ParameterCondition.serializer(), text)
            assertEquals(condition, read, "the shape did not survive the round trip: $text")
        }
    }

    @Test
    fun `the text of a condition tells two conditions that differ apart`() {
        val field = ParameterCondition.Comparison(
            ParameterOperand.Field("mode"),
            ParameterOperator.EQUALS,
            ParameterOperand.Literal("fast"),
        )
        val other = ParameterCondition.Comparison(
            ParameterOperand.Field("mode"),
            ParameterOperator.EQUALS,
            ParameterOperand.Literal("slow"),
        )
        val operator = ParameterCondition.Comparison(
            ParameterOperand.Field("mode"),
            ParameterOperator.NOT_EQUALS,
            ParameterOperand.Literal("fast"),
        )
        val grouped = ParameterCondition.All(listOf(field))

        assertNotEquals(field.canonicalText(), other.canonicalText())
        assertNotEquals(field.canonicalText(), operator.canonicalText())
        assertNotEquals(field.canonicalText(), grouped.canonicalText())
        assertEquals(field.canonicalText(), field.canonicalText())
    }

    @Test
    fun `the text of a condition names the parameters it reads`() {
        val condition = ParameterCondition.All(
            listOf(
                ParameterCondition.Comparison(
                    ParameterOperand.Field("a"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("x"),
                ),
                ParameterCondition.Comparison(
                    ParameterOperand.Field("b"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("y"),
                ),
            ),
        )

        assertEquals(setOf("a", "b"), condition.referencedParameters())
        assertTrue(
            ParameterCondition.Comparison(
                ParameterOperand.Literal("x"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("x"),
            ).referencedParameters().isEmpty(),
            "a comparison of two texts reads no parameter",
        )
    }
}
