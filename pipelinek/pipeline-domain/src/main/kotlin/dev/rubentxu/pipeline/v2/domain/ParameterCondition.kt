package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The condition a parameter's applicability or its obligation depends on.
 *
 * ## What this is
 *
 * A rule carried as DATA and never as code. The condition travels with the declaration of the
 * parameter to the service, to the child and to the manifest, and it is digested with the
 * contract, so it has to be a shape another runtime can read: a condition that carried a
 * lambda could be serialized by nothing and checked by no one.
 *
 * ## The shapes
 *
 * The set is closed, so a reader of a condition has to name every shape it can meet:
 *
 * - [Comparison] relates two operands with one [ParameterOperator].
 * - [All] holds when every condition it carries holds; an empty [All] holds.
 * - [Any] holds when at least one of the conditions it carries holds; an empty [Any] does not.
 * - [Not] holds when the condition it carries does not hold.
 *
 * ## What it does NOT do
 *
 * It does not decide whether a condition holds, and it does not know what an absent parameter
 * means: the validator of the parameter channel owns both. This type carries the rule so that
 * it can be projected, serialized, digested and checked against.
 */
@Serializable
sealed interface ParameterCondition {

    /**
     * A comparison of two operands with one operator.
     *
     * The operands are a declared parameter ([ParameterOperand.Field]) or a text
     * ([ParameterOperand.Literal]), and the operator says which relation between them the
     * condition asserts. A comparison between two fields is the one that makes a condition
     * depend on another parameter's value.
     */
    @Serializable
    @SerialName("comparison")
    data class Comparison(
        val left: ParameterOperand,
        val operator: ParameterOperator,
        val right: ParameterOperand,
    ) : ParameterCondition

    /**
     * The condition that holds when EVERY condition it carries holds.
     *
     * An empty [All] holds: it asserts nothing that could fail, which is what a conjunction
     * of no conditions means.
     */
    @Serializable
    @SerialName("all")
    data class All(val conditions: List<ParameterCondition>) : ParameterCondition

    /**
     * The condition that holds when AT LEAST ONE of the conditions it carries holds.
     *
     * An empty [Any] does not hold: it asserts something that no condition can satisfy.
     */
    @Serializable
    @SerialName("any")
    data class Any(val conditions: List<ParameterCondition>) : ParameterCondition

    /**
     * The condition that holds when the condition it carries does NOT hold.
     */
    @Serializable
    @SerialName("not")
    data class Not(val condition: ParameterCondition) : ParameterCondition

    /**
     * The names of the declared parameters this condition reads.
     *
     * The set is what the dependency graph of a declaration is built from: a parameter whose
     * condition reads another one cannot be resolved before it.
     */
    fun referencedParameters(): Set<String> = when (this) {
        is Comparison -> left.referencedParameters() + right.referencedParameters()
        is All -> referencedBy(conditions)
        is Any -> referencedBy(conditions)
        is Not -> condition.referencedParameters()
    }

    /**
     * The canonical text of this condition, used to name a declaration by digest.
     *
     * Two conditions that differ in anything — an operand, an operator, the grouping of the
     * shapes — never share the text, and the text of a condition that reads nothing is
     * different from the text of one that reads a parameter of the same name.
     */
    fun canonicalText(): String = when (this) {
        is Comparison -> buildString {
            append("cmp(")
            append(left.canonicalText())
            append(operator.name.length).append(':').append(operator.name)
            append(right.canonicalText())
            append(')')
        }

        is All -> canonicalTextOf("all", conditions)
        is Any -> canonicalTextOf("any", conditions)
        is Not -> "not(" + condition.canonicalText() + ")"
    }
}

/**
 * The side of a comparison: a declared parameter or a text.
 *
 * A [Field] names another parameter of the SAME declaration, and a [Literal] is a text the
 * comparison holds against. The two are different statements: a field is a value the run
 * provides and a literal is a value the author wrote, and a condition that mixes them is the
 * ordinary case.
 */
@Serializable
sealed interface ParameterOperand {

    /**
     * The declared parameter [name], read as its effective value.
     */
    @Serializable
    @SerialName("field")
    data class Field(val name: String) : ParameterOperand

    /**
     * The text [value], written by the author.
     */
    @Serializable
    @SerialName("literal")
    data class Literal(val value: String) : ParameterOperand

    /**
     * The names of the declared parameters this operand reads.
     */
    fun referencedParameters(): Set<String> = when (this) {
        is Field -> setOf(name)
        is Literal -> emptySet()
    }

    /**
     * The canonical text of this operand, used to name a declaration by digest.
     */
    fun canonicalText(): String = when (this) {
        is Field -> "f" + name.length.toString() + ":" + name
        is Literal -> "l" + value.length.toString() + ":" + value
    }
}

/**
 * The relation a comparison asserts between its two operands.
 *
 * The values of the parameters travel as TEXTS, so the equality operators relate texts and
 * the ordering operators relate NUMBERS: a text that is not a base-ten integer satisfies no
 * ordering, and the declaration of a comparison that could never relate two numbers is
 * refused by the validator of the parameter channel.
 */
@Serializable
enum class ParameterOperator {

    /** The two operands carry the same text. */
    EQUALS,

    /** The two operands carry different texts. */
    NOT_EQUALS,

    /** The left operand names a number smaller than the right one. */
    LESS_THAN,

    /** The left operand names a number not greater than the right one. */
    LESS_OR_EQUAL,

    /** The left operand names a number greater than the right one. */
    GREATER_THAN,

    /** The left operand names a number not smaller than the right one. */
    GREATER_OR_EQUAL,
}

/**
 * The names the conditions of [conditions] read.
 */
private fun referencedBy(conditions: List<ParameterCondition>): Set<String> {
    val names = LinkedHashSet<String>()
    for (condition in conditions) {
        names.addAll(condition.referencedParameters())
    }
    return names
}

/**
 * The canonical text of [conditions] under the name [shape].
 *
 * The count comes first so that two groupings of the same conditions are two texts, and the
 * text of every condition is self-delimiting, so the whole is unambiguous.
 */
private fun canonicalTextOf(shape: String, conditions: List<ParameterCondition>): String =
    buildString {
        append(shape).append('(')
        append(conditions.size).append(';')
        for (condition in conditions) {
            append(condition.canonicalText())
        }
        append(')')
    }
