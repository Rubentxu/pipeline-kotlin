package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.serializer

/**
 * The projection of the conditional semantics of a declaration to JSON Schema 2020-12.
 *
 * ## What the standard vocabulary CAN carry
 *
 * The obligation a condition states: the if keyword says when, the then keyword says
 * what the obligation is while it holds, and the else of a parameter that is not part of
 * the run while its condition fails says that it may not be delivered at all.
 *
 * ## What it CANNOT carry
 *
 * A comparison between two parameters, and an ordering between two texts: JSON Schema
 * relates a property with a CONSTANT and not with another property, and its numeric bounds
 * do not apply to a text. A condition that reads a parameter with a declared default is
 * carried neither: the engine evaluates it over the effective values and a JSON Schema
 * validator sees only the submission. What the standard vocabulary cannot carry is declared
 * under the product keyword, and it is never projected as if it could.
 */
internal object ConditionalProjection {
    /**
     * The standard form of the conditions of the declaration, or null when there is none to
     * carry.
     */
    fun standardConditions(declaration: List<ParameterSpec>): JsonArray? {
        val declared = declaration.associateBy { it.name }
        val entries = buildJsonArray {
            for (spec in declaration) {
                val activity = spec.activeIf
                if (activity != null) {
                    val condition = standardOf(activity, declared)
                    if (condition != null) {
                        add(
                            buildJsonObject {
                                put("if", condition)
                                if (spec.required) {
                                    put("then", buildJsonObject {
                                        put("required", JsonArray(listOf(JsonPrimitive(spec.name))))
                                    })
                                }
                                put("else", buildJsonObject {
                                    put("not", buildJsonObject {
                                        put("required", JsonArray(listOf(JsonPrimitive(spec.name))))
                                    })
                                })
                            },
                        )
                    }
                }
                val obligation = spec.requiredIf
                if (obligation != null && spec.required) {
                    val condition = standardOf(obligation, declared)
                    if (condition != null) {
                        add(
                            buildJsonObject {
                                put("if", condition)
                                put("then", buildJsonObject {
                                    put("required", JsonArray(listOf(JsonPrimitive(spec.name))))
                                })
                            },
                        )
                    }
                }
            }
        }
        return if (entries.isEmpty()) null else entries
    }

    /**
     * The standard form of one condition, or null when the standard vocabulary cannot carry
     * it.
     */
    private fun standardOf(
        condition: ParameterCondition,
        declared: Map<String, ParameterSpec>,
    ): JsonObject? = when (condition) {
        is ParameterCondition.Comparison -> standardComparison(condition, declared)
        is ParameterCondition.All -> standardGroup("allOf", condition.conditions, declared)
        is ParameterCondition.Any -> standardGroup("anyOf", condition.conditions, declared)
        is ParameterCondition.Not -> {
            val inner = standardOf(condition.condition, declared)
            if (inner == null) null else buildJsonObject { put("not", inner) }
        }
    }

    /**
     * The standard form of a group of conditions, or null when one of them cannot be carried.
     */
    private fun standardGroup(
        keyword: String,
        conditions: List<ParameterCondition>,
        declared: Map<String, ParameterSpec>,
    ): JsonObject? {
        val parts = mutableListOf<JsonObject>()
        for (condition in conditions) {
            val standard = standardOf(condition, declared) ?: return null
            parts.add(standard)
        }
        return buildJsonObject { put(keyword, JsonArray(parts)) }
    }

    /**
     * The standard form of one comparison, or null when the standard vocabulary cannot carry
     * it.
     *
     * A comparison is carried when it relates a parameter with a constant: JSON Schema has a
     * constant to compare a property with and has none to compare two properties with.
     */
    private fun standardComparison(
        comparison: ParameterCondition.Comparison,
        declared: Map<String, ParameterSpec>,
    ): JsonObject? {
        if (comparison.operator != ParameterOperator.EQUALS &&
            comparison.operator != ParameterOperator.NOT_EQUALS
        ) {
            return null
        }
        val leftField = comparison.left as? ParameterOperand.Field
        val rightField = comparison.right as? ParameterOperand.Field
        val leftLiteral = comparison.left as? ParameterOperand.Literal
        val rightLiteral = comparison.right as? ParameterOperand.Literal
        if (leftField == null && rightField == null) {
            if (leftLiteral == null || rightLiteral == null) return null
            val holds = if (comparison.operator == ParameterOperator.EQUALS) {
                leftLiteral.value == rightLiteral.value
            } else {
                leftLiteral.value != rightLiteral.value
            }
            return if (holds) {
                buildJsonObject { }
            } else {
                buildJsonObject { put("not", buildJsonObject { }) }
            }
        }
        val field = leftField ?: rightField ?: return null
        val literal = (if (leftField != null) rightLiteral else leftLiteral) ?: return null
        val spec = declared[field.name] ?: return null
        // The engine evaluates over the EFFECTIVE values, so a parameter with a declared
        // default may carry that default when nothing was delivered, and a JSON Schema
        // validator sees only the submission. The condition is carried by the product keyword.
        if (spec.defaultValue != ParameterDefault.Absent) return null
        val property = buildJsonObject {
            if (comparison.operator == ParameterOperator.NOT_EQUALS) {
                put("not", buildJsonObject { put("const", JsonPrimitive(literal.value)) })
            } else {
                put("const", JsonPrimitive(literal.value))
            }
        }
        return buildJsonObject {
            put("properties", buildJsonObject { put(field.name, property) })
            put("required", JsonArray(listOf(JsonPrimitive(field.name))))
        }
    }

    /**
     * The conditional rules of the declaration, as the product keyword carries them, or null
     * when the declaration states none.
     *
     * The keyword carries EVERY conditionality of the declaration, the ones the standard
     * vocabulary carries and the ones it cannot, so a consumer of this product reads the whole
     * rule from one place and never has to guess what the standard part left out.
     */
    fun conditionalRules(declaration: List<ParameterSpec>): JsonObject? {
        val parameters = buildJsonArray {
            for (spec in declaration) {
                val activity = spec.activeIf
                val obligation = spec.requiredIf
                val conditional = spec.defaultValue as? ParameterDefault.Conditional
                if (activity == null && obligation == null && conditional == null) {
                    continue
                }
                add(
                    buildJsonObject {
                        put("name", JsonPrimitive(spec.name))
                        activity?.let { put("activeIf", conditionJson(it)) }
                        obligation?.let { put("requiredIf", conditionJson(it)) }
                        conditional?.let { default ->
                            put(
                                "defaultWhen",
                                buildJsonObject {
                                    put("condition", conditionJson(default.condition))
                                    put("whenTrue", defaultJson(default.whenTrue))
                                    put("whenFalse", defaultJson(default.whenFalse))
                                },
                            )
                        }
                    },
                )
            }
        }
        if (parameters.isEmpty()) return null
        return buildJsonObject {
            put("evaluatedOver", JsonPrimitive("effective-values"))
            put("note", JsonPrimitive(CONDITIONAL_NOTE))
            put("parameters", parameters)
        }
    }

    /**
     * The condition as the JSON that carries it.
     */
    private fun conditionJson(condition: ParameterCondition): JsonElement =
        Json.encodeToJsonElement(serializer<ParameterCondition>(), condition)

    /**
     * The default as the JSON that carries it.
     */
    private fun defaultJson(default: ParameterDefault): JsonElement =
        Json.encodeToJsonElement(serializer<ParameterDefault>(), default)

    /**
     * The keyword that carries the conditionality the standard vocabulary cannot carry.
     *
     * The name follows the vendor extension convention (`x-`), so a standard reader treats
     * the value as an annotation it ignores instead of applying a rule this product never
     * meant it to apply.
     */
    const val DECLARED_CONDITIONAL: String = "x-pipelinek-conditional"

    /**
     * The rule the conditionality is evaluated by, stated where the conditionality travels.
     */
    private const val CONDITIONAL_NOTE: String =
        "the engine evaluates these conditions over the EFFECTIVE values of the run: the " +
            "value a caller delivered, or the default the declaration names when nothing was " +
            "delivered. A JSON Schema validator sees only the submission, so a condition that " +
            "reads a parameter with a declared default is carried here and not in the standard " +
            "keywords, and a comparison between two parameters or an ordering between two " +
            "texts is carried here because JSON Schema relates a property with a constant."
}
