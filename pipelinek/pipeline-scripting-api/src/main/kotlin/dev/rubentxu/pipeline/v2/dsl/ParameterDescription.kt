package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.BoundedRegex
import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonArray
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
 * ## What the PRESENTATION is and is not
 *
 * The presentation a pipeline declares is a SECTION of this document, under the product keyword
 * `x-pipelinek-form`: the pages and groups the fields sit in, the label each one carries and
 * the widget that edits it. It is optional, a standard reader ignores it, and a document
 * without it is the descriptor every consumer already reads.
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
     * The keyword that carries the provider a parameter takes its texts from.
     *
     * It is a vendor keyword and not a standard one: JSON Schema has no vocabulary for a
     * set that a provider decides, and a standard reader ignores the value instead of
     * applying a rule this product never meant it to apply.
     */
    private const val DECLARED_OPTIONS: String = "x-pipelinek-options"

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
     * The document is the LEGACY descriptor: it carries the values and no presentation, and a
     * consumer that reads it is reading the document it already reads. The presentation a
     * pipeline declares is a section of the same document, and its absence is not a gap.
     *
     * @throws IllegalArgumentException when [RunInputs.declarationRefusal] refuses
     *   [declaration]; the message carries the reason code and the detail of the refusal.
     */
    fun of(declaration: List<ParameterSpec>): JsonObject = of(declaration, null)

    /**
     * The description of [declaration], with the presentation [form] the pipeline declares.
     *
     * The description is the JSON Schema of the values, and the presentation is a SECTION of
     * it: the section a consumer reads to draw the form, and the part of the document a
     * standard reader ignores. A pipeline that declares no form is described by the values
     * alone, and that document is the one every consumer already reads: the section is
     * optional, never a replacement.
     *
     * @param declaration the parameters the pipeline declares
     * @param form the presentation the pipeline declares, or null when it declares none
     * @throws IllegalArgumentException when [RunInputs.declarationRefusal] refuses
     *   [declaration]; the message carries the reason code and the detail of the refusal.
     */
    fun of(declaration: List<ParameterSpec>, form: dev.rubentxu.pipeline.v2.domain.FormDescriptor?): JsonObject {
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
            ConditionalProjection.conditionalRules(declaration)?.let {
                put(ConditionalProjection.DECLARED_CONDITIONAL, it)
            }
            ConditionalProjection.standardObligations(declaration)?.let { put("allOf", it) }
            FormDescription.uiSchemaOf(declaration, form)?.let {
                put(FormDescription.DECLARED_FORM, it)
            }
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
        spec.options?.let { put(DECLARED_OPTIONS, declaredOptionsOf(it)) }
    }

    /**
     * The reference to the provider a parameter takes its texts from.
     *
     * The document carries the REFERENCE and never the texts the provider offers: the texts
     * are resolved when a run is admitted, and a descriptor that carried them would be a
     * document with one answer frozen in it. A consumer that reads the reference knows which
     * provider to ask and what the question depends on, and asks it itself.
     */
    private fun declaredOptionsOf(source: ParameterOptionSource): JsonObject = buildJsonObject {
        put("provider", JsonPrimitive(source.providerId))
        put(
            "dependencies",
            JsonArray(
                source.dependencies.map { dependency ->
                    buildJsonObject {
                        put("parameter", JsonPrimitive(dependency.parameter))
                        put("type", JsonPrimitive(dependency.type))
                    }
                },
            ),
        )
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
            RunInputs.TYPE_DYNAMIC -> emptyList()
            else -> spec.constraints.allowedValues.orEmpty()
        }

    /**
     * The names of the parameters a caller has to deliver.
     *
     * It is the obligation the declaration states, and not a reading of the default: a
     * required parameter is listed even when it carries a default, and an optional parameter
     * that declares none is not listed.
     *
     * A parameter whose obligation is CONDITIONAL is not listed here: the obligation of a
     * parameter is the conjunction of its being part of the run, of its being required and of
     * its conditional obligation holding, and the conditional rules that carry that
     * conjunction are the ones that list it.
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
}
