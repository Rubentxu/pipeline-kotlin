package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.BoundedRegex
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * The description of a declaration of parameters: the same contract, written in the shape a
 * consumer can read.
 *
 * ## What this is
 *
 * A JSON Schema 2020-12 document that says which parameters a pipeline accepts, what type
 * each one has, which of them are required, what a caller may send for a closed set and the
 * declarative constraints a value has to satisfy. The standard vocabulary is used only where a
 * standard keyword means what this product enforces: `enum`, `minLength`, `maxLength`,
 * `default`, and `pattern` (anchored, because JSON Schema matches a pattern anywhere in the
 * value while the engine matches it in full, and written as an ECMAScript expression evaluated
 * with the Unicode flag). The numeric range and the format travel under the product keyword
 * `x-pipelinek-constraints`, because the standard `minimum`, `maximum` and `format` do not
 * enforce over a text value: JSON Schema ignores a numeric bound on a text, and reads `format`
 * as an annotation unless the `format-assertion` vocabulary is enabled.
 *
 * ## Why it is a REPRESENTATION and not another authority
 *
 * Because the contract has ONE owner: the declaration the author wrote. This document is a
 * FUNCTION of that declaration — there is no second contract to maintain and no file that can
 * drift from the script. The one that CHECKS the values is the validator
 * ([RunInputs]), and it speaks the vocabulary of the declaration, not the vocabulary of this
 * document: a caller that builds its inputs from here and has them checked there is using
 * the same declaration from both sides.
 *
 * ## Why the shape is the one of JSON Schema and not one of the product's
 *
 * Because the consumer of a contract is usually not this product: a form, a linter, another
 * tool. A shape the product invented would need a reader invented too, and the reader would
 * know nothing about anything else. JSON Schema is a shape other tools already read.
 *
 * ## Why the required ones are the ones the declaration marks as required
 *
 * Because that is the same rule the validator applies: a parameter is required when the
 * declaration says so, and the obligation is independent of the value by default. A required
 * parameter may carry a default and an optional parameter may declare none. The two answers
 * cannot disagree, because they read the same declaration.
 */
object ParameterDescription {

    /**
     * The dialect of the document.
     *
     * It is written in the document itself, so a consumer that reads the document knows which
     * rules it is written against without having to ask.
     */
    const val DIALECT: String = "https://json-schema.org/draft/2020-12/schema"

    /**
     * The keyword that carries the constraints the standard vocabulary does not enforce over a
     * text value: the numeric range and the format.
     *
     * The name follows the vendor extension convention (`x-`), so a standard reader treats the
     * value as an annotation it ignores instead of applying a rule this product never meant it
     * to apply.
     */
    private const val DECLARED_CONSTRAINTS: String = "x-pipelinek-constraints"

    /**
     * The description of [declaration].
     *
     * The declaration is read and not interpreted: the type of each parameter is the name the
     * declaration gave it and every declared constraint is projected field by field. A
     * declaration a run refuses is NOT described: the schema of an inadmissible declaration
     * would be a form whose every submission the validator refuses. The judgment is
     * [RunInputs.declarationRefusal], the same one [RunInputs.of] applies, so the projection
     * and the run cannot disagree about what is admissible.
     *
     * @throws IllegalArgumentException when [RunInputs.declarationRefusal] refuses
     *   [declaration]; the message carries the reason code and the detail of the refusal.
     */
    fun of(declaration: List<ParameterSpec>): JsonObject {
        RunInputs.declarationRefusal(declaration)?.let { refusal ->
            throw IllegalArgumentException(
                "the declaration is one a run refuses (${refusal.reason}): ${refusal.detail}",
            )
        }
        return buildJsonObject {
            put("\$schema", JsonPrimitive(DIALECT))
            put("type", JsonPrimitive("object"))
            put("properties", propertiesOf(declaration))
            put("required", requiredOf(declaration))
            put("propertyNames", propertyNames())
            put("additionalProperties", JsonPrimitive(false))
            conditionalRules(declaration)?.let { put(DECLARED_CONDITIONAL, it) }
            standardConditions(declaration)?.let { put("allOf", it) }
        }
    }

    /**
     * The rules the NAME of a parameter has to follow.
     *
     * ## Why they are here
     *
     * Because the description has to describe the same contract the validator checks, and
     * the validator refuses a name that is not the shape of a name or that belongs to the
     * product. A description that said nothing about the names would let a consumer build a
     * request the product refuses, and the two would be describing different contracts.
     */
    private fun propertyNames(): JsonObject = buildJsonObject {
        put("pattern", JsonPrimitive(NAME_PATTERN))
        put(
            "not",
            buildJsonObject {
                put("pattern", JsonPrimitive(RESERVED_PATTERN))
            },
        )
    }

    /**
     * The properties of the description: one per declared parameter.
     *
     * The properties are in the order of the declaration, so two descriptions of the same
     * declaration are the same text.
     */
    private fun propertiesOf(declaration: List<ParameterSpec>): JsonObject = buildJsonObject {
        for (spec in declaration) {
            put(spec.name, propertyOf(spec))
        }
    }

    /**
     * The property of one parameter.
     *
     * ## Why every value is a TEXT
     *
     * Because the values of the parameters travel as texts, and the description has to
     * describe what travels: a consumer that read this schema and built a JSON boolean out
     * of it would send something the product refuses. A boolean is therefore described as a
     * text with the two texts it accepts.
     *
     * A closed set is described with its texts, so a consumer can offer the choices instead
     * of guessing them. A default is described when the parameter declares one: the value a
     * caller gets when it delivers nothing, and an empty default is described as the empty
     * text instead of being omitted. A description is described only when the declaration
     * carries one: `null` means the parameter declares none, and an empty description is the
     * empty text the author wrote.
     */
    private fun propertyOf(spec: ParameterSpec): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("string"))
        spec.description?.let { put("description", JsonPrimitive(it)) }
        val accepted = acceptedTextsOf(spec)
        if (accepted.isNotEmpty()) {
            put("enum", JsonArray(accepted.map { JsonPrimitive(it) }))
        }
        val constraints = spec.constraints
        constraints.pattern?.let { put("pattern", JsonPrimitive(BoundedRegex.anchored(it))) }
        constraints.minLength?.let { put("minLength", JsonPrimitive(it)) }
        constraints.maxLength?.let { put("maxLength", JsonPrimitive(it)) }
        declaredConstraintsOf(constraints)?.let { put(DECLARED_CONSTRAINTS, it) }
        spec.defaultValue.textOrNull()?.let { put("default", JsonPrimitive(it)) }
    }

    /**
     * The constraints the document carries under `x-pipelinek-constraints`, or null when the
     * declaration declares none of them.
     *
     * ## Why a product keyword and not the standard names
     *
     * Because the standard keywords mean something else than this declaration says: `minimum`
     * and `maximum` constrain a JSON number and a JSON Schema validator ignores them on a
     * text, and `format` is an annotation unless a consumer enables the `format-assertion`
     * vocabulary. Written at the top level they would describe a rule no standard validator
     * applies while the declaration applies it to the text. The three constraints therefore
     * travel together under a vendor keyword, which a standard reader ignores and a reader of
     * this product reads as what it is.
     */
    private fun declaredConstraintsOf(constraints: ParameterConstraints): JsonObject? {
        if (constraints.minimum == null && constraints.maximum == null && constraints.format == null) {
            return null
        }
        return buildJsonObject {
            constraints.minimum?.let { put("minimum", JsonPrimitive(it)) }
            constraints.maximum?.let { put("maximum", JsonPrimitive(it)) }
            constraints.format?.let { put("format", JsonPrimitive(it.wireName)) }
        }
    }

    /**
     * The texts a parameter accepts, or nothing when it accepts any text.
     */
    private fun acceptedTextsOf(spec: ParameterSpec): List<String> =
        when (spec.type) {
            RunInputs.TYPE_BOOLEAN -> listOf("true", "false")
            RunInputs.TYPE_CHOICE -> spec.choices
            else -> spec.constraints.allowedValues.orEmpty()
        }

    /**
     * The names of the parameters a caller has to deliver.
     *
     * It is the obligation the declaration states, and not a reading of the default: a
     * required parameter is listed even when it carries a default, and an optional parameter
     * that declares none is not listed.
     */
    private fun requiredOf(declaration: List<ParameterSpec>): JsonArray = buildJsonArray {
        for (spec in declaration) {
            if (spec.required && spec.requiredIf == null && spec.activeIf == null) {
                add(JsonPrimitive(spec.name))
            }
        }
    }

    /**
     * The shape the NAME of a parameter has to have, as a regular expression.
     *
     * It is the validator's own pattern, read and not copied: a description that spelled the
     * shape a second time would be a second rule, and two rules about the same thing are two
     * rules that can disagree.
     *
     * It is ANCHORED, because the pattern of JSON Schema is not: it matches when the
     * expression matches anywhere in the name.
     */
    private val NAME_PATTERN: String = "^${RunInputs.NAME_PATTERN.pattern}$"

    /**
     * The prefixes the product owns, as a regular expression.
     *
     * It is built from the validator's own prefixes, read and not copied, for the same reason
     * the shape of a name is. Each prefix is escaped for the declared dialect: an ECMAScript
     * expression read with the Unicode flag refuses an escape before a character that is not
     * a syntax character, so the escape is the one that dialect reads and not a quoting form
     * of another flavour.
     */
    private val RESERVED_PATTERN: String =
        RunInputs.RESERVED_PREFIXES.joinToString("|", prefix = "^(", postfix = ")") {
            escapeForPattern(it)
        }

    /** The characters an unescaped pattern of the declared dialect reads as operators. */
    private const val PATTERN_SYNTAX: String = "\\^$.|?*+()[]{}/"

    /**
     * [text] as the literal body of a pattern in the declared dialect.
     *
     * Every syntax character is escaped one by one and every line terminator is written as
     * its escape sequence; any other character stands for itself. Quoting the whole text
     * with a pair of delimiters is not an option: that quoting form belongs to another regex
     * flavour, and this dialect reads the escape of a letter as an error when the Unicode
     * flag is on.
     */
    private fun escapeForPattern(text: String): String = buildString {
        for (character in text) {
            when {
                character in PATTERN_SYNTAX -> append('\\').append(character)
                character == '\n' -> append("\\n")
                character == '\r' -> append("\\r")
                character == '\u2028' -> append("\\u2028")
                character == '\u2029' -> append("\\u2029")
                else -> append(character)
            }
        }
    }

    /**
     * The standard vocabulary's own form of the conditions of the declaration, or null when
     * there is none to carry.
     *
     * ## What JSON Schema 2020-12 CAN carry
     *
     * The obligation a condition states: `if` says when, `then` says what the obligation is
     * while it holds, and the `else` of a parameter that is not part of the run while its
     * condition fails says that it may not be delivered at all.
     *
     * ## What it CANNOT carry
     *
     * A comparison between two parameters, and an ordering between two texts: JSON Schema
     * relates a property with a CONSTANT and not with another property, and its numeric
     * bounds do not apply to a text. A condition that reads a parameter with a declared
     * default is carried neither: the engine evaluates it over the effective values and a
     * JSON Schema validator sees only the submission. What the standard vocabulary cannot
     * carry is declared under the product keyword, and it is never projected as if it could.
     */
    private fun standardConditions(declaration: List<ParameterSpec>): JsonArray? {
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
    private fun conditionalRules(declaration: List<ParameterSpec>): JsonObject? {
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
    private const val DECLARED_CONDITIONAL: String = "x-pipelinek-conditional"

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
