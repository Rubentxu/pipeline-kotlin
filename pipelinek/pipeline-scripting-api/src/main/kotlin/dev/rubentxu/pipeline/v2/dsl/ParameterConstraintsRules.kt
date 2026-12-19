package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.BoundedRegex
import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/** The first constraint a text value breaks, and the rule it was expected to satisfy. */
internal data class ConstraintViolation(val constraint: String, val expected: String)

/**
 * The rules that decide whether a declaration's constraints are legal for its type.
 *
 * The checks are pure and return the refusal that names the parameter, the constraint and the
 * reason; they do not read a value. Their order is fixed so the same declaration always
 * produces the same refusal.
 */
internal object ParameterConstraintDeclaration {

    /** The refusal of [spec]'s constraints, or null when every declared constraint is legal. */
    fun refusal(spec: ParameterSpec): RunInputsRefusal? {
        val constraints = spec.constraints
        if (constraints.isEmpty) return null
        return typeRefusal(spec)
            ?: patternRefusal(spec)
            ?: lengthRefusal(spec)
            ?: rangeRefusal(spec)
            ?: enumRefusal(spec)
    }

    private fun typeRefusal(spec: ParameterSpec): RunInputsRefusal? {
        val constraints = spec.constraints
        if (spec.type == RunInputs.TYPE_BOOLEAN) {
            return RunInputsRefusal.TheConstraintIsNotLegal(
                spec.name,
                firstConstraintName(constraints),
                "a boolean parameter accepts only 'true' and 'false' and declares no constraints",
            )
        }
        if (spec.type == RunInputs.TYPE_CHOICE) {
            if (constraints.allowedValues != null) {
                return RunInputsRefusal.TheConstraintIsNotLegal(
                    spec.name,
                    "enum",
                    "a choice parameter already declares its closed set in 'choices'",
                )
            }
            if (constraints.minimum != null || constraints.maximum != null) {
                return RunInputsRefusal.TheConstraintIsNotLegal(
                    spec.name,
                    "range",
                    "a choice parameter is not a numeric text and declares no range",
                )
            }
        }
        if (spec.type == RunInputs.TYPE_DYNAMIC) {
            if (constraints.allowedValues != null) {
                return RunInputsRefusal.TheConstraintIsNotLegal(
                    spec.name,
                    "enum",
                    "a parameter that takes its texts from a provider has no closed set of " +
                        "its own to declare",
                )
            }
            if (constraints.minimum != null || constraints.maximum != null) {
                return RunInputsRefusal.TheConstraintIsNotLegal(
                    spec.name,
                    "range",
                    "a parameter that takes its texts from a provider is not a numeric text " +
                        "and declares no range",
                )
            }
        }
        return null
    }

    private fun patternRefusal(spec: ParameterSpec): RunInputsRefusal? {
        val expression = spec.constraints.pattern ?: return null
        val reason = BoundedRegex.refusalOf(expression) ?: return null
        return RunInputsRefusal.TheConstraintIsNotLegal(spec.name, "pattern", reason)
    }

    private fun lengthRefusal(spec: ParameterSpec): RunInputsRefusal? {
        val minimum = spec.constraints.minLength
        val maximum = spec.constraints.maxLength
        if (minimum != null && minimum < 0) {
            return RunInputsRefusal.TheConstraintIsNotLegal(
                spec.name,
                "minLength",
                "a length bound may not be negative",
            )
        }
        if (maximum != null && maximum < 0) {
            return RunInputsRefusal.TheConstraintIsNotLegal(
                spec.name,
                "maxLength",
                "a length bound may not be negative",
            )
        }
        if (minimum != null && maximum != null && minimum > maximum) {
            return RunInputsRefusal.TheConstraintIsNotLegal(
                spec.name,
                "minLength",
                "the lower length bound " + minimum + " exceeds the upper bound " + maximum,
            )
        }
        return null
    }

    private fun rangeRefusal(spec: ParameterSpec): RunInputsRefusal? {
        val minimum = spec.constraints.minimum ?: return null
        val maximum = spec.constraints.maximum ?: return null
        if (minimum > maximum) {
            return RunInputsRefusal.TheConstraintIsNotLegal(
                spec.name,
                "range",
                "the lower bound " + minimum + " exceeds the upper bound " + maximum,
            )
        }
        return null
    }

    private fun enumRefusal(spec: ParameterSpec): RunInputsRefusal? {
        val allowed = spec.constraints.allowedValues ?: return null
        if (allowed.isEmpty()) {
            return RunInputsRefusal.TheConstraintIsNotLegal(
                spec.name,
                "enum",
                "a closed set has to declare at least one accepted text",
            )
        }
        for (value in allowed) {
            if (value.isBlank()) {
                return RunInputsRefusal.TheConstraintIsNotLegal(
                    spec.name,
                    "enum",
                    "a closed set may not carry a blank text",
                )
            }
        }
        return null
    }

    private fun firstConstraintName(constraints: ParameterConstraints): String {
        if (constraints.pattern != null) return "pattern"
        if (constraints.minLength != null) return "minLength"
        if (constraints.maxLength != null) return "maxLength"
        if (constraints.minimum != null || constraints.maximum != null) return "range"
        if (constraints.allowedValues != null) return "enum"
        if (constraints.format != null) return "format"
        return "constraints"
    }
}

/**
 * The rules that decide whether a text value or a default satisfies a declaration's constraints.
 *
 * The checks are pure and the order is fixed — pattern, length, range, closed set, format — so
 * a value that breaks several constraints always answers with the same one.
 */
internal object ParameterConstraintCheck {

    /** The first constraint [value] breaks, or null when it satisfies every declared constraint. */
    fun violation(spec: ParameterSpec, value: String): ConstraintViolation? {
        val constraints = spec.constraints
        if (constraints.isEmpty) return null
        constraints.pattern?.let { expression ->
            if (!BoundedRegex.matches(expression, value)) {
                return ConstraintViolation("pattern", "a full match of '" + expression + "'")
            }
        }
        val length = value.codePointCount(0, value.length)
        constraints.minLength?.let { bound ->
            if (length < bound) return ConstraintViolation("minLength", "at least " + bound + " characters")
        }
        constraints.maxLength?.let { bound ->
            if (length > bound) return ConstraintViolation("maxLength", "at most " + bound + " characters")
        }
        if (constraints.minimum != null || constraints.maximum != null) {
            rangeViolation(constraints, value)?.let { return it }
        }
        constraints.allowedValues?.let { allowed ->
            if (value !in allowed) return ConstraintViolation("enum", "one of " + allowed)
        }
        constraints.format?.let { format ->
            if (!format.accepts(value)) return ConstraintViolation("format", format.wireName)
        }
        return null
    }

    private fun rangeViolation(constraints: ParameterConstraints, value: String): ConstraintViolation? {
        val expected = rangeExpectation(constraints)
        val number = parseCanonicalInteger(value)
        if (number == null) return ConstraintViolation("range", expected)
        constraints.minimum?.let { lower ->
            if (number < lower) return ConstraintViolation("range", expected)
        }
        constraints.maximum?.let { upper ->
            if (number > upper) return ConstraintViolation("range", expected)
        }
        return null
    }

    private fun rangeExpectation(constraints: ParameterConstraints): String {
        val lower = constraints.minimum
        val upper = constraints.maximum
        return when {
            lower != null && upper != null -> "a base-ten integer between " + lower + " and " + upper
            lower != null -> "a base-ten integer of at least " + lower
            upper != null -> "a base-ten integer of at most " + upper
            else -> "a base-ten integer"
        }
    }

    private fun parseCanonicalInteger(value: String): Long? {
        if (value.isEmpty() || value.length > 20) return null
        var index = 0
        if (value[0] == '-') {
            index = 1
            if (value.length == 1) return null
        }
        if (value[index] == '0' && value.length > index + 1) return null
        for (position in index until value.length) {
            val digit = value[position]
            if (digit < '0' || digit > '9') return null
        }
        if (value == "-0") return null
        return value.toLongOrNull()
    }
}
