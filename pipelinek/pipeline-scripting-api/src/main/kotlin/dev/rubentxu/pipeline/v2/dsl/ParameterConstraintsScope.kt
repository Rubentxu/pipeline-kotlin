package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterFormat

/**
 * Receiver scope of the constraint block of a parameter declaration.
 *
 * A block declares constraints as data: each builder stores the rule in the
 * [ParameterConstraints] the declaration carries, and the DSL never evaluates a value against
 * them. Calling a builder twice replaces the rule of that family. The declaration is judged by
 * the validator of the parameter channel, which is the owner of the rules.
 */
@ParametersDslMarker
class ParameterConstraintsScope {
    private var pattern: String? = null
    private var minLength: Int? = null
    private var maxLength: Int? = null
    private var minimum: Long? = null
    private var maximum: Long? = null
    private var allowedValues: List<String>? = null
    private var format: ParameterFormat? = null

    /** Requires the value to match [expression] in full, within the bounded regular-expression dialect. */
    fun pattern(expression: String) {
        pattern = expression
    }

    /** Requires the value to have between [min] and [max] Unicode code points; either bound may be absent. */
    fun length(min: Int? = null, max: Int? = null) {
        minLength = min
        maxLength = max
    }

    /** Requires the value to be a base-ten integer between [min] and [max]; either bound may be absent. */
    fun range(min: Long? = null, max: Long? = null) {
        minimum = min
        maximum = max
    }

    /** Requires the value to be one of [values]. */
    fun allowed(vararg values: String) {
        allowedValues = values.toList()
    }

    /** Requires the value to satisfy [format]. */
    fun format(format: ParameterFormat) {
        this.format = format
    }

    internal fun build(): ParameterConstraints = ParameterConstraints(
        pattern = pattern,
        minLength = minLength,
        maxLength = maxLength,
        minimum = minimum,
        maximum = maximum,
        allowedValues = allowedValues,
        format = format,
    )
}
