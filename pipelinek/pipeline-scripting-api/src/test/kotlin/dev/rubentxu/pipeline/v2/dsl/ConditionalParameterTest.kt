package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The conditional semantics of a declaration: the judge that admits it, the resolution that
 * evaluates it, and the three states a parameter can be in.
 *
 * ## The guarantees under trial
 *
 *  - the condition is DATA: it is carried by the declaration as a typed expression, and it
 *    carries no code;
 *  - a declaration whose condition names a parameter that is not declared, whose comparison
 *    can never relate its two sides, or whose conditions depend on each other in a cycle is
 *    REFUSED BY NAME, and it is refused by the one judge the run, the manifest and the
 *    projection use;
 *  - the three states stay three: a parameter nobody provisioned is ABSENT, one delivered as
 *    the empty text is a VALUE, and one whose condition does not hold is INACTIVE;
 *  - an inactive parameter is not part of the run: it carries no value, it is not exported and
 *    its obligation is suspended.
 */
class ConditionalParameterTest {

    @Test
    fun `the DSL builds the conditional rules as data and not as code`() {
        val spec = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("token", required = false)
                requiredIf("token") { field("mode") isEqualTo text("secure") }
                activeIf("token") { field("mode") isEqualTo text("advanced") }
                string("timeout", required = false)
                defaultWhen("timeout") {
                    condition { field("mode") isEqualTo text("fast") }
                    whenTrue("30")
                    whenFalse("60")
                }
            }
        }

        val token = spec.parameters[1]
        assertEquals(
            ParameterCondition.Comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("secure"),
            ),
            token.requiredIf,
            "the condition travels as a typed expression",
        )
        assertEquals(
            ParameterCondition.Comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("advanced"),
            ),
            token.activeIf,
        )
        assertEquals(
            ParameterDefault.Conditional(
                ParameterCondition.Comparison(
                    ParameterOperand.Field("mode"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("fast"),
                ),
                ParameterDefault.Text("30"),
                ParameterDefault.Text("60"),
            ),
            spec.parameters[2].defaultValue,
            "the conditional default travels as the two defaults it chooses between",
        )
    }

    @Test
    fun `a condition that names a parameter the declaration does not declare is refused by name`() {
        val refusal = RunInputs.declarationRefusal(
            listOf(
                spec("token", required = false),
                spec("other", required = false, requiredIf = field("missing")),
            ),
        )

        assertNotNull(refusal, "a condition that reads an undeclared parameter was accepted")
        assertEquals("the-condition-references-an-undeclared-parameter", refusal!!.reason)
        val named = assertInstanceOf(
            RunInputsRefusal.TheConditionReferencesAnUndeclaredParameter::class.java,
            refusal,
        )
        assertEquals("other", named.parameter)
        assertTrue(named.referenced.contains("missing"), "the refusal names the parameter read")
    }

    @Test
    fun `a comparison that can never relate its two sides is refused by name`() {
        val refusal = RunInputs.declarationRefusal(
            listOf(
                spec("deploy", type = RunInputs.TYPE_BOOLEAN),
                spec(
                    "token",
                    required = false,
                    requiredIf = comparison(
                        ParameterOperand.Field("deploy"),
                        ParameterOperator.EQUALS,
                        ParameterOperand.Literal("yes-please"),
                    ),
                ),
            ),
        )

        assertNotNull(refusal, "a comparison against a boolean with a text was accepted")
        assertEquals("the-condition-compares-incompatible-types", refusal!!.reason)
    }

    @Test
    fun `an ordering over a parameter that cannot name a number is refused by name`() {
        val refusal = RunInputs.declarationRefusal(
            listOf(
                spec("deploy", type = RunInputs.TYPE_BOOLEAN),
                spec(
                    "token",
                    required = false,
                    requiredIf = comparison(
                        ParameterOperand.Field("deploy"),
                        ParameterOperator.GREATER_THAN,
                        ParameterOperand.Literal("1"),
                    ),
                ),
            ),
        )

        assertNotNull(refusal, "an ordering over a boolean was accepted")
        assertEquals("the-condition-compares-incompatible-types", refusal!!.reason)
    }

    @Test
    fun `a cycle of conditions is refused and the cycle is named`() {
        val direct = RunInputs.declarationRefusal(
            listOf(
                spec("a", required = false, requiredIf = field("b")),
                spec("b", required = false, requiredIf = field("a")),
            ),
        )
        assertNotNull(direct, "a cycle of two conditions was accepted")
        assertEquals("the-condition-forms-a-cycle", direct!!.reason)
        assertTrue(
            direct.detail.contains("a") && direct.detail.contains("b"),
            "the refusal names the parameters of the cycle: ${direct.detail}",
        )

        val transitive = RunInputs.declarationRefusal(
            listOf(
                spec("a", required = false, requiredIf = field("b")),
                spec("b", required = false, requiredIf = field("c")),
                spec("c", required = false, requiredIf = field("a")),
            ),
        )
        assertNotNull(transitive, "a cycle of three conditions was accepted")
        assertEquals("the-condition-forms-a-cycle", transitive!!.reason)
    }

    @Test
    fun `a parameter whose condition holds is required and one whose condition does not is not`() {
        val declaration = listOf(
            spec("mode", required = false),
            spec("token", required = true, requiredIf = fieldIs("mode", "secure")),
        )

        val withMode = RunInputs.of(declaration, mapOf("mode" to "secure"))
        assertInstanceOf(
            RunInputsOutcome.Refused::class.java,
            withMode,
            "the condition holds and the parameter was not delivered",
        )
        assertEquals(
            "the-parameter-is-missing",
            (withMode as RunInputsOutcome.Refused).refusal.reason,
        )

        val withoutMode = RunInputs.of(declaration, mapOf("mode" to "fast"))
        val accepted = assertInstanceOf(RunInputsOutcome.Accepted::class.java, withoutMode)
        assertEquals(
            mapOf("mode" to "fast"),
            accepted.inputs.values,
            "the obligation does not hold and the parameter keeps the value it was given",
        )
    }

    @Test
    fun `a referenced parameter that is absent does not satisfy the condition`() {
        val declaration = listOf(
            spec("mode", required = false),
            spec("token", required = true, requiredIf = fieldIs("mode", "secure")),
        )

        val outcome = RunInputs.of(declaration, emptyMap())

        val accepted = assertInstanceOf(RunInputsOutcome.Accepted::class.java, outcome)
        assertFalse(
            accepted.inputs.values.containsKey("token"),
            "the obligation does not hold while the parameter it reads carries no value",
        )
    }

    @Test
    fun `a referenced parameter delivered as the empty text is a value and it satisfies the condition`() {
        val declaration = listOf(
            spec("mode", required = false),
            spec("token", required = true, requiredIf = fieldIs("mode", "")),
        )

        val refused = RunInputs.of(declaration, mapOf("mode" to ""))
        assertInstanceOf(RunInputsOutcome.Refused::class.java, refused)
        assertEquals(
            "the-parameter-is-missing",
            (refused as RunInputsOutcome.Refused).refusal.reason,
            "the empty text is a value and the condition that reads it holds",
        )
    }

    @Test
    fun `a comparison between two fields holds when they carry the same value`() {
        val declaration = listOf(
            spec("left", required = false),
            spec("right", required = false),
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

        val same = RunInputs.of(declaration, mapOf("left" to "a", "right" to "a"))
        assertInstanceOf(RunInputsOutcome.Refused::class.java, same)

        val different = RunInputs.of(declaration, mapOf("left" to "a", "right" to "b"))
        assertInstanceOf(RunInputsOutcome.Accepted::class.java, different)
    }

    @Test
    fun `the conditional default is the one the condition chooses`() {
        val declaration = listOf(
            spec("mode", required = false),
            spec(
                "timeout",
                required = false,
                defaultValue = ParameterDefault.Conditional(
                    fieldIs("mode", "fast"),
                    ParameterDefault.Text("30"),
                    ParameterDefault.Text("60"),
                ),
            ),
        )

        val fast = assertInstanceOf(
            RunInputsOutcome.Accepted::class.java,
            RunInputs.of(declaration, mapOf("mode" to "fast")),
        )
        assertEquals("30", fast.inputs.values["timeout"])

        val slow = assertInstanceOf(
            RunInputsOutcome.Accepted::class.java,
            RunInputs.of(declaration, mapOf("mode" to "slow")),
        )
        assertEquals("60", slow.inputs.values["timeout"])
    }

    @Test
    fun `an inactive parameter carries no value and is not exported`() {
        var typed: ParameterValue? = null
        var read: String? = null

        PipelineInputs.of(mapOf("mode" to "fast")).pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("token", required = false)
                activeIf("token") { field("mode") isEqualTo text("secure") }
            }
            typed = paramValue("token")
            read = env("token")
        }

        assertEquals(
            ParameterValue.Inactive,
            typed,
            "an inactive parameter is neither a value nor an absent one",
        )
        assertNull(read, "an inactive parameter is not part of the environment of the run")
    }

    @Test
    fun `a value delivered for an inactive parameter is refused by name`() {
        val declaration = listOf(
            spec("mode", required = false),
            spec("token", required = false, activeIf = fieldIs("mode", "secure")),
        )

        val outcome = RunInputs.of(declaration, mapOf("mode" to "fast", "token" to "x"))

        val refused = assertInstanceOf(RunInputsOutcome.Refused::class.java, outcome)
        assertEquals("the-parameter-is-inactive", refused.refusal.reason)
        assertTrue(
            refused.refusal.detail.contains("token"),
            "the refusal names the parameter: ${refused.refusal.detail}",
        )
    }

    @Test
    fun `an inactive parameter does not satisfy the condition that reads it`() {
        val declaration = listOf(
            spec("mode", required = false),
            spec("gate", required = false, activeIf = fieldIs("mode", "secure")),
            spec("token", required = true, requiredIf = fieldIs("gate", "open")),
        )

        val outcome = RunInputs.of(declaration, mapOf("mode" to "fast"))

        val accepted = assertInstanceOf(
            RunInputsOutcome.Accepted::class.java,
            outcome,
            "the parameter the condition reads is inactive and carries no value",
        )
        assertFalse(
            accepted.inputs.values.containsKey("token"),
            "the obligation does not hold and the parameter carries no value",
        )
        assertFalse(
            accepted.inputs.values.containsKey("gate"),
            "an inactive parameter is not part of the values of the run",
        )
    }

    @Test
    fun `the canonical text of a request tells declarations with different conditions apart`() {
        val plain = listOf(spec("token", required = false))
        val conditional = listOf(spec("token", required = false, requiredIf = fieldIs("mode", "secure")))

        assertFalse(
            RunInputs.canonicalText(plain, emptyMap()) ==
                RunInputs.canonicalText(conditional, emptyMap()),
            "two declarations that differ in their conditions are two requests",
        )
    }

    /**
     * A parameter of the declaration the rows build.
     */
    private fun spec(
        name: String,
        type: String = RunInputs.TYPE_STRING,
        required: Boolean = false,
        requiredIf: ParameterCondition? = null,
        activeIf: ParameterCondition? = null,
        defaultValue: ParameterDefault = ParameterDefault.Absent,
    ): ParameterSpec = ParameterSpec(
        name = name,
        type = type,
        defaultValue = defaultValue,
        required = required,
        requiredIf = requiredIf,
        activeIf = activeIf,
    )

    /**
     * The condition that says that the parameter [name] carries [value].
     */
    private fun fieldIs(name: String, value: String): ParameterCondition = comparison(
        ParameterOperand.Field(name),
        ParameterOperator.EQUALS,
        ParameterOperand.Literal(value),
    )

    /**
     * The condition that says that the parameter [name] carries [value].
     */
    private fun field(name: String): ParameterCondition = comparison(
        ParameterOperand.Field(name),
        ParameterOperator.EQUALS,
        ParameterOperand.Literal("secure"),
    )

    /**
     * The comparison of two operands.
     */
    private fun comparison(
        left: ParameterOperand,
        operator: ParameterOperator,
        right: ParameterOperand,
    ): ParameterCondition = ParameterCondition.Comparison(left, operator, right)
}
