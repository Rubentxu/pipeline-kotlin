package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The conditional semantics of a declaration, on the wire.
 *
 * ## The guarantee under trial
 *
 * The condition travels with the declaration: the service receives the rule it has to apply
 * and the digest that names the contract covers it, so two contracts that differ only in
 * their conditions are two contracts. A line that carries a shape the protocol does not
 * admit is a malformed line and not an exception.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ServiceConditionalParametersTest {

    @Test
    fun `the condition of a declaration travels with it and comes back the same`() {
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

        val encoded = ServiceCodec.encodeParameterContract(declaration)
        val decoded = ParameterContractCodec.decodeParameterContract(encoded)

        assertEquals(declaration, decoded, "the declaration came back with its condition")
        val condition = encoded[1].jsonObject["activeIf"] ?: encoded[1].jsonObject["requiredIf"]
        assertTrue(condition != null, "the condition travels on the wire")
    }

    @Test
    fun `the conditional default of a declaration travels with it`() {
        val declaration = listOf(
            spec("mode"),
            spec(
                "timeout",
                defaultValue = ParameterDefault.Conditional(
                    comparison(
                        ParameterOperand.Field("mode"),
                        ParameterOperator.EQUALS,
                        ParameterOperand.Literal("fast"),
                    ),
                    ParameterDefault.Text("30"),
                    ParameterDefault.Text("60"),
                ),
            ),
        )

        val encoded = ServiceCodec.encodeParameterContract(declaration)
        val decoded = ParameterContractCodec.decodeParameterContract(encoded)

        assertEquals(declaration, decoded)
        val whenTrue = encoded[1].jsonObject["defaultWhen"]?.jsonObject?.get("whenTrue")?.jsonObject
        assertEquals("text", whenTrue?.get("type")?.jsonPrimitive?.content)
        assertEquals("30", whenTrue?.get("value")?.jsonPrimitive?.content)
    }

    @Test
    fun `the digest of a contract tells two declarations with different conditions apart`() {
        val plain = listOf(spec("token", required = true))
        val conditional = listOf(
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

        assertNotEquals(
            ServiceCodec.parameterContractDigest(plain),
            ServiceCodec.parameterContractDigest(conditional),
            "two declarations that differ in their conditions are two contracts",
        )
    }

    @Test
    fun `a line that carries a condition the protocol does not admit is a malformed line`() {
        val malformed = kotlinx.serialization.json.JsonArray(
            listOf(
                kotlinx.serialization.json.buildJsonObject {
                    put("name", JsonPrimitive("token"))
                    put("type", JsonPrimitive("string"))
                    put("activeIf", JsonPrimitive("not-a-condition"))
                },
            ),
        )

        assertNull(
            ParameterContractCodec.decodeParameterContract(malformed),
            "a condition that is not a condition refuses the whole declaration",
        )
    }

    private fun spec(
        name: String,
        required: Boolean = false,
        defaultValue: ParameterDefault = ParameterDefault.Absent,
        requiredIf: ParameterCondition? = null,
    ): ParameterSpec = ParameterSpec(
        name = name,
        type = "string",
        defaultValue = defaultValue,
        required = required,
        requiredIf = requiredIf,
    )

    private fun comparison(
        left: ParameterOperand,
        operator: ParameterOperator,
        right: ParameterOperand,
    ): ParameterCondition = ParameterCondition.Comparison(left, operator, right)
}
