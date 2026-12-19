package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The state a parameter is in, once the conditions of the declaration are evaluated.
 *
 * The three states are DISTINCT and never collapse into one another:
 *
 * - [Value] is a parameter that carries a value: the one a caller delivered, or the one its
 *   declaration names as the default;
 * - [Absent] is a parameter nobody provisioned: it was not delivered and its declaration
 *   names no default;
 * - [Inactive] is a parameter whose [ParameterSpec.activeIf] condition does not hold: it is
 *   not part of THIS run at all, it carries no value and it is not exported.
 */
internal sealed interface ParameterState {

    /** The parameter carries the text [text]. */
    data class Value(val text: String) : ParameterState

    /** The parameter was not provisioned and its declaration names no default. */
    data object Absent : ParameterState

    /** The parameter's condition does not hold, so the parameter is not part of the run. */
    data object Inactive : ParameterState
}

/**
 * The parameters of a run, resolved over the values the run was given.
 *
 * The resolution is the ONE place where a condition is evaluated and a default is chosen, and
 * it is evaluated over the EFFECTIVE values: the value a caller delivered, or the default the
 * declaration names when nothing was delivered. The values it reads are the ones the run was
 * given — the carrier of a durable run, the options of a local invocation — and never the
 * state of the process.
 */
internal class ParameterResolution(
    /** The state of every declared parameter, by name. */
    val states: Map<String, ParameterState>,
    /** The effective values of the ACTIVE parameters, by name. */
    val values: Map<String, String>,
    /** The names of the parameters whose obligation holds. */
    val required: Set<String>,
) {

    /** The state of the parameter [name], or [ParameterState.Absent] when it is not declared. */
    fun stateOf(name: String): ParameterState = states[name] ?: ParameterState.Absent
}

/**
 * The judge of the conditional semantics of a declaration.
 *
 * ## Why the judge and the resolution are two objects
 *
 * Because they are one rule read in two moments: the judge answers whether the conditions of
 * a declaration can be interpreted at all, and the resolution ([ConditionalResolution])
 * answers what they say over the values of a run. A declaration whose conditions name a
 * parameter that is not declared, whose comparison can never relate its two sides, or whose
 * conditions depend on each other in a cycle is refused by name, and it is refused BEFORE it
 * is projected, described or run.
 *
 * ## The three states of a parameter
 *
 * - ABSENT: nobody delivered the parameter and its declaration names no default. It carries no
 *   value, it is not exported, and a condition that reads it does not hold.
 * - EMPTY: the parameter was delivered as the empty text. It is a VALUE, and a condition that
 *   reads it compares the empty text.
 * - INACTIVE: the condition of the parameter does not hold. The parameter is not part of the
 *   run: it carries no value, it is not exported, its obligation is suspended, and a caller
 *   that delivers a value for it is refused.
 */
internal object ConditionalParameters {

    /**
     * The refusal of a declaration whose conditions cannot be interpreted, or null when they
     * can.
     *
     * The checks are, in order: every parameter a condition reads is declared; every comparison
     * can relate its two sides; and the conditions of the declaration do not depend on each
     * other in a cycle.
     */
    fun refusal(declaration: List<ParameterSpec>): RunInputsRefusal? {
        val declared = declaration.associateBy { it.name }
        for (spec in declaration) {
            for (condition in conditionsOf(spec)) {
                val undeclared = condition.referencedParameters() - declared.keys
                if (undeclared.isNotEmpty()) {
                    return RunInputsRefusal.TheConditionReferencesAnUndeclaredParameter(
                        parameter = spec.name,
                        referenced = undeclared.sorted().joinToString(", "),
                    )
                }
                impossibleComparison(spec, condition, declared)?.let { return it }
            }
        }
        return cycleRefusal(declaration)
    }

    /**
     * The conditions [spec] declares: the one that says whether it is part of the run, the one
     * that says when its obligation holds, and the one that chooses its default.
     */
    fun conditionsOf(spec: ParameterSpec): List<ParameterCondition> {
        val conditions = mutableListOf<ParameterCondition>()
        spec.activeIf?.let { conditions.add(it) }
        spec.requiredIf?.let { conditions.add(it) }
        collectDefaultConditions(spec.defaultValue, conditions)
        return conditions
    }

    /**
     * The parameters [spec] reads, by the conditions it declares.
     */
    fun referencedBy(spec: ParameterSpec): Set<String> {
        val names = LinkedHashSet<String>()
        for (condition in conditionsOf(spec)) {
            names.addAll(condition.referencedParameters())
        }
        return names
    }

    /**
     * The conditions of a default, and of the defaults a conditional default chooses between.
     */
    private fun collectDefaultConditions(
        default: ParameterDefault,
        conditions: MutableList<ParameterCondition>,
    ) {
        if (default is ParameterDefault.Conditional) {
            conditions.add(default.condition)
            collectDefaultConditions(default.whenTrue, conditions)
            collectDefaultConditions(default.whenFalse, conditions)
        }
    }

    /**
     * The refusal of a comparison that can never relate its two sides, or null when it can.
     *
     * A comparison is impossible when a literal does not fit the type of the parameter it is
     * compared with — a boolean parameter compared with a text that is not a boolean, a choice
     * parameter compared with a text outside its set — and when an ordering operator relates
     * a side that is not a number.
     */
    private fun impossibleComparison(
        spec: ParameterSpec,
        condition: ParameterCondition,
        declared: Map<String, ParameterSpec>,
    ): RunInputsRefusal? = when (condition) {
        is ParameterCondition.Comparison -> comparisonRefusal(spec, condition, declared)
        is ParameterCondition.All -> condition.conditions
            .firstNotNullOfOrNull { impossibleComparison(spec, it, declared) }

        is ParameterCondition.Any -> condition.conditions
            .firstNotNullOfOrNull { impossibleComparison(spec, it, declared) }

        is ParameterCondition.Not -> impossibleComparison(spec, condition.condition, declared)
    }

    /**
     * The refusal of one comparison, or null when it can relate its two sides.
     */
    private fun comparisonRefusal(
        spec: ParameterSpec,
        comparison: ParameterCondition.Comparison,
        declared: Map<String, ParameterSpec>,
    ): RunInputsRefusal? {
        literalMismatch(spec, comparison.left, comparison.right, declared)?.let { return it }
        literalMismatch(spec, comparison.right, comparison.left, declared)?.let { return it }
        if (comparison.operator.isOrdering()) {
            notNumeric(spec, comparison.left, declared)?.let { return it }
            notNumeric(spec, comparison.right, declared)?.let { return it }
        }
        return null
    }

    /**
     * The refusal of a literal that does not fit the type of the parameter it is compared
     * with, or null when it fits.
     */
    private fun literalMismatch(
        spec: ParameterSpec,
        literalSide: ParameterOperand,
        otherSide: ParameterOperand,
        declared: Map<String, ParameterSpec>,
    ): RunInputsRefusal? {
        if (literalSide !is ParameterOperand.Literal) return null
        if (otherSide !is ParameterOperand.Field) return null
        val other = declared[otherSide.name] ?: return null
        val value = literalSide.value
        val fits = when (other.type) {
            RunInputs.TYPE_BOOLEAN -> value == "true" || value == "false"
            RunInputs.TYPE_CHOICE -> value in other.choices
            else -> true
        }
        if (fits) return null
        return RunInputsRefusal.TheConditionComparesIncompatibleTypes(
            parameter = spec.name,
            why = "the text '" + value + "' cannot be the value of the parameter '" + other.name +
                "', which is of the type '" + other.type + "'",
        )
    }

    /**
     * The refusal of a side an ordering operator cannot relate, or null when it can.
     *
     * The values travel as texts, so only a parameter of the type `string` can name a number,
     * and only a text that is a base-ten integer names one.
     */
    private fun notNumeric(
        spec: ParameterSpec,
        side: ParameterOperand,
        declared: Map<String, ParameterSpec>,
    ): RunInputsRefusal? = when (side) {
        is ParameterOperand.Literal -> if (side.value.toLongOrNull() == null) {
            RunInputsRefusal.TheConditionComparesIncompatibleTypes(
                parameter = spec.name,
                why = "the text '" + side.value + "' is not a number and cannot be ordered",
            )
        } else {
            null
        }

        is ParameterOperand.Field -> {
            val other = declared[side.name]
            if (other != null && other.type != RunInputs.TYPE_STRING) {
                RunInputsRefusal.TheConditionComparesIncompatibleTypes(
                    parameter = spec.name,
                    why = "the parameter '" + other.name + "' is of the type '" + other.type +
                        "' and cannot be ordered",
                )
            } else {
                null
            }
        }
    }

    /**
     * The refusal of a declaration whose conditions depend on each other in a cycle, or null
     * when they do not.
     *
     * The cycle is named by the parameters it goes through, so the author sees which
     * declarations have to change.
     */
    private fun cycleRefusal(declaration: List<ParameterSpec>): RunInputsRefusal? {
        val graph = declaration.associate { spec -> spec.name to referencedBy(spec) }
        val path = ArrayDeque<String>()
        val onPath = HashSet<String>()
        val done = HashSet<String>()
        for (spec in declaration) {
            val cycle = visitForCycle(spec.name, graph, path, onPath, done)
            if (cycle != null) {
                return RunInputsRefusal.TheConditionFormsACycle(cycle.joinToString(" -> "))
            }
        }
        return null
    }

    /**
     * The cycle [name] takes part in, or null when it takes part in none.
     */
    private fun visitForCycle(
        name: String,
        graph: Map<String, Set<String>>,
        path: ArrayDeque<String>,
        onPath: HashSet<String>,
        done: HashSet<String>,
    ): List<String>? {
        if (name in onPath) {
            val cycle = path.toList()
            val start = cycle.indexOf(name)
            return cycle.subList(start, cycle.size) + name
        }
        if (name in done) return null
        onPath.add(name)
        path.addLast(name)
        for (next in graph[name].orEmpty().sorted()) {
            val cycle = visitForCycle(next, graph, path, onPath, done)
            if (cycle != null) return cycle
        }
        path.removeLast()
        onPath.remove(name)
        done.add(name)
        return null
    }
}

/**
 * The evaluation of the conditional semantics of a declaration over the values of a run.
 *
 * ## The rules of a comparison
 *
 * A comparison holds only when BOTH of its operands carry a value, and it relates their
 * canonical texts. A parameter that is absent or inactive carries no value, so a comparison
 * that reads it does not hold — including a [ParameterOperator.NOT_EQUALS], which says "both
 * carry a value and they differ" and not "the other one is something else".
 */
internal object ConditionalResolution {

    /**
     * The state of every declared parameter, over the values [delivered] carries.
     *
     * The parameters are resolved in the order their conditions allow: a parameter is resolved
     * after every parameter its own conditions read, so a condition never reads a value that
     * was not resolved yet.
     */
    fun resolve(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
    ): ParameterResolution {
        val states = LinkedHashMap<String, ParameterState>()
        val values = LinkedHashMap<String, String>()
        val required = LinkedHashSet<String>()
        for (spec in orderOf(declaration)) {
            val activity = spec.activeIf
            val active = activity == null || holds(activity, values)
            if (!active) {
                states[spec.name] = ParameterState.Inactive
                continue
            }
            val text = delivered[spec.name] ?: defaultText(spec.defaultValue, values)
            if (text == null) {
                states[spec.name] = ParameterState.Absent
            } else {
                states[spec.name] = ParameterState.Value(text)
                values[spec.name] = text
            }
            val obligation = spec.requiredIf
            val obligated = spec.required && (obligation == null || holds(obligation, values))
            if (obligated) {
                required.add(spec.name)
            }
        }
        return ParameterResolution(states, values, required)
    }

    /**
     * The declared parameters in the order their conditions allow them to be resolved.
     *
     * A parameter comes after every parameter its own conditions read. A declaration whose
     * conditions form a cycle cannot be ordered that way, and the judge refuses it; the order
     * still resolves every parameter, so a read of an unjudged declaration answers instead of
     * looping.
     */
    private fun orderOf(declaration: List<ParameterSpec>): List<ParameterSpec> {
        val byName = declaration.associateBy { it.name }
        val ordered = mutableListOf<ParameterSpec>()
        val placed = HashSet<String>()
        val visiting = HashSet<String>()
        for (spec in declaration) {
            place(spec, byName, placed, visiting, ordered)
        }
        return ordered
    }

    /**
     * Places [spec] after every parameter its conditions read.
     */
    private fun place(
        spec: ParameterSpec,
        byName: Map<String, ParameterSpec>,
        placed: HashSet<String>,
        visiting: HashSet<String>,
        ordered: MutableList<ParameterSpec>,
    ) {
        if (spec.name in placed) return
        if (!visiting.add(spec.name)) return
        for (referenced in ConditionalParameters.referencedBy(spec).sorted()) {
            val other = byName[referenced] ?: continue
            place(other, byName, placed, visiting, ordered)
        }
        visiting.remove(spec.name)
        placed.add(spec.name)
        ordered.add(spec)
    }

    /**
     * Whether [condition] holds over the values [values] carries.
     *
     * A comparison holds only when both of its operands carry a value: a parameter that is
     * absent or inactive carries none, so a comparison that reads it does not hold.
     */
    private fun holds(condition: ParameterCondition, values: Map<String, String>): Boolean =
        when (condition) {
            is ParameterCondition.Comparison -> {
                val left = textOf(condition.left, values)
                val right = textOf(condition.right, values)
                left != null && right != null && relates(left, condition.operator, right)
            }

            is ParameterCondition.All -> condition.conditions.all { holds(it, values) }
            is ParameterCondition.Any -> condition.conditions.any { holds(it, values) }
            is ParameterCondition.Not -> !holds(condition.condition, values)
        }

    /**
     * The text [operand] carries over the values [values], or null when it carries none.
     */
    private fun textOf(operand: ParameterOperand, values: Map<String, String>): String? =
        when (operand) {
            is ParameterOperand.Field -> values[operand.name]
            is ParameterOperand.Literal -> operand.value
        }

    /**
     * Whether [left] and [right] stand in the relation [operator] names.
     *
     * The equality operators relate the texts; the ordering operators relate the numbers the
     * texts name, and a text that is not a base-ten integer satisfies no ordering.
     */
    private fun relates(left: String, operator: ParameterOperator, right: String): Boolean =
        when (operator) {
            ParameterOperator.EQUALS -> left == right
            ParameterOperator.NOT_EQUALS -> left != right
            ParameterOperator.LESS_THAN -> ordered(left, right) { it < 0 }
            ParameterOperator.LESS_OR_EQUAL -> ordered(left, right) { it <= 0 }
            ParameterOperator.GREATER_THAN -> ordered(left, right) { it > 0 }
            ParameterOperator.GREATER_OR_EQUAL -> ordered(left, right) { it >= 0 }
        }

    /**
     * Whether the numbers [left] and [right] name stand in the relation [relation], or false
     * when either of them is not a number.
     */
    private fun ordered(left: String, right: String, relation: (Int) -> Boolean): Boolean {
        val first = left.toLongOrNull() ?: return false
        val second = right.toLongOrNull() ?: return false
        return relation(first.compareTo(second))
    }

    /**
     * The text [default] names over the values [values], or null when it names none.
     */
    private fun defaultText(default: ParameterDefault, values: Map<String, String>): String? =
        when (default) {
            is ParameterDefault.Absent -> null
            is ParameterDefault.Text -> default.value
            is ParameterDefault.Flag -> default.value.toString()
            is ParameterDefault.Conditional -> defaultText(
                if (holds(default.condition, values)) default.whenTrue else default.whenFalse,
                values,
            )
        }
}

/**
 * Whether the operator orders its operands.
 */
private fun ParameterOperator.isOrdering(): Boolean = when (this) {
    ParameterOperator.LESS_THAN,
    ParameterOperator.LESS_OR_EQUAL,
    ParameterOperator.GREATER_THAN,
    ParameterOperator.GREATER_OR_EQUAL,
    -> true

    ParameterOperator.EQUALS,
    ParameterOperator.NOT_EQUALS,
    -> false
}
