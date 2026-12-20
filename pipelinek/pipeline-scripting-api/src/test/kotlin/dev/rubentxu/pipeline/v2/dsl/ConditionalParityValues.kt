package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The values the parity grid delivers to a parameter.
 *
 * ## Why the values are the ones the declaration names
 *
 * Because the grid has to cover the CLASSES of value a parameter can carry and not every
 * text: the literals the declaration compares against — each one of them can open a branch —
 * one value that opens no branch, and the ABSENCE of the parameter. A text outside that set
 * is indistinguishable from the value that opens no branch, so delivering it again would
 * measure nothing new.
 */
internal object ConditionalParityValues {

    /**
     * The values a parameter of [declaration] can carry, the absent one included.
     */
    fun of(declaration: List<ParameterSpec>): List<String?> =
        (literalsOf(declaration) + INERT).distinct() + null

    /**
     * The literals the conditions of the declaration compare against.
     */
    private fun literalsOf(declaration: List<ParameterSpec>): List<String> =
        declaration.flatMap { spec -> ConditionalParameters.conditionsOf(spec) }
            .flatMap { literalsOf(it) }

    /**
     * The literals one condition compares against.
     */
    private fun literalsOf(condition: ParameterCondition): List<String> = when (condition) {
        is ParameterCondition.Comparison ->
            listOfNotNull(condition.left.literal(), condition.right.literal())

        is ParameterCondition.All -> condition.conditions.flatMap { literalsOf(it) }
        is ParameterCondition.Any -> condition.conditions.flatMap { literalsOf(it) }
        is ParameterCondition.Not -> literalsOf(condition.condition)
    }

    /**
     * The text the operand names, or null when it names a parameter instead.
     */
    private fun ParameterOperand.literal(): String? = (this as? ParameterOperand.Literal)?.value

    /**
     * The value that opens no branch of any condition.
     */
    private const val INERT: String = "x"
}
