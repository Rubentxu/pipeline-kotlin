package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator

/**
 * Receiver scope of the condition of a parameter declaration.
 *
 * ## What it builds
 *
 * The typed expression the declaration carries: a comparison of two operands, or a grouping of
 * comparisons. The scope is a FACTORY and not a builder — every call answers the expression it
 * names — so the block of a condition IS the expression.
 *
 * ## What it is NOT
 *
 * It is not code that travels. The block builds a [ParameterCondition], and the condition is
 * data that the service, the child and the manifest read; the DSL never evaluates it, and the
 * validator of the parameter channel is the one that judges whether the declaration may say
 * it.
 */
@ParametersDslMarker
class ParameterConditionScope {

    /**
     * The declared parameter [name], read as its effective value.
     *
     * The name is the one the declaration gives the parameter; a name the declaration does not
     * declare is refused by the validator of the parameter channel, which names it.
     */
    fun field(name: String): ParameterOperand.Field = ParameterOperand.Field(name)

    /**
     * The text [value], written by the author.
     */
    fun text(value: String): ParameterOperand.Literal = ParameterOperand.Literal(value)

    /**
     * The condition that holds when both operands carry the same text.
     *
     * A comparison holds only when BOTH operands carry a value, so a comparison that reads a
     * parameter nobody provisioned does not hold.
     */
    infix fun ParameterOperand.isEqualTo(other: ParameterOperand): ParameterCondition =
        ParameterCondition.Comparison(this, ParameterOperator.EQUALS, other)

    /**
     * The condition that holds when both operands carry a value and those values differ.
     */
    infix fun ParameterOperand.isNotEqualTo(other: ParameterOperand): ParameterCondition =
        ParameterCondition.Comparison(this, ParameterOperator.NOT_EQUALS, other)

    /**
     * The condition that holds when the left operand names a number smaller than the right one.
     */
    infix fun ParameterOperand.isLessThan(other: ParameterOperand): ParameterCondition =
        ParameterCondition.Comparison(this, ParameterOperator.LESS_THAN, other)

    /**
     * The condition that holds when the left operand names a number not greater than the right
     * one.
     */
    infix fun ParameterOperand.isLessOrEqualTo(other: ParameterOperand): ParameterCondition =
        ParameterCondition.Comparison(this, ParameterOperator.LESS_OR_EQUAL, other)

    /**
     * The condition that holds when the left operand names a number greater than the right one.
     */
    infix fun ParameterOperand.isGreaterThan(other: ParameterOperand): ParameterCondition =
        ParameterCondition.Comparison(this, ParameterOperator.GREATER_THAN, other)

    /**
     * The condition that holds when the left operand names a number not smaller than the right
     * one.
     */
    infix fun ParameterOperand.isGreaterOrEqualTo(other: ParameterOperand): ParameterCondition =
        ParameterCondition.Comparison(this, ParameterOperator.GREATER_OR_EQUAL, other)

    /**
     * The condition that holds when EVERY condition it carries holds.
     *
     * An empty conjunction holds: it asserts nothing that could fail.
     */
    fun allOf(vararg conditions: ParameterCondition): ParameterCondition =
        ParameterCondition.All(conditions.toList())

    /**
     * The condition that holds when AT LEAST ONE of the conditions it carries holds.
     *
     * An empty disjunction does not hold: it asserts something no condition can satisfy.
     */
    fun anyOf(vararg conditions: ParameterCondition): ParameterCondition =
        ParameterCondition.Any(conditions.toList())

    /**
     * The condition that holds when the condition it carries does NOT hold.
     */
    fun not(condition: ParameterCondition): ParameterCondition =
        ParameterCondition.Not(condition)
}

/**
 * Receiver scope of the conditional default of a parameter declaration.
 *
 * The scope names the condition that chooses the default and the two defaults it chooses
 * between: the one the parameter carries while the condition holds and the one it carries while
 * it does not. A branch is a default and not a text, so a boolean parameter chooses between
 * two booleans.
 */
@ParametersDslMarker
class ParameterConditionalDefaultScope {
    private var chosen: ParameterCondition? = null
    private var trueBranch: ParameterDefault? = null
    private var falseBranch: ParameterDefault = ParameterDefault.Absent

    /**
     * The condition that chooses between the two defaults.
     */
    fun condition(block: ParameterConditionScope.() -> ParameterCondition) {
        chosen = block(ParameterConditionScope())
    }

    /**
     * The parameter carries the text [text] while the condition holds.
     */
    fun whenTrue(text: String) {
        trueBranch = ParameterDefault.Text(text)
    }

    /**
     * The parameter carries the boolean [flag] while the condition holds.
     */
    fun whenTrue(flag: Boolean) {
        trueBranch = ParameterDefault.Flag(flag)
    }

    /**
     * The parameter carries the text [text] while the condition does not hold.
     */
    fun whenFalse(text: String) {
        falseBranch = ParameterDefault.Text(text)
    }

    /**
     * The parameter carries the boolean [flag] while the condition does not hold.
     */
    fun whenFalse(flag: Boolean) {
        falseBranch = ParameterDefault.Flag(flag)
    }

    /**
     * The default the declaration of the parameter [name] carries.
     *
     * @throws IllegalArgumentException when the block declares no condition, or no value while
     *   the condition holds: a conditional default that says nothing is not a default.
     */
    internal fun build(name: String): ParameterDefault.Conditional {
        val condition = chosen ?: throw IllegalArgumentException(
            "the conditional default of the parameter '$name' declares no condition",
        )
        val whenTrue = trueBranch ?: throw IllegalArgumentException(
            "the conditional default of the parameter '$name' declares no value while its " +
                "condition holds",
        )
        return ParameterDefault.Conditional(condition, whenTrue, falseBranch)
    }
}
