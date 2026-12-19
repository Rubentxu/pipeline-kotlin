package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer

/**
 * The declaration of a parameter on the wire: the shape it travels in, the digest that names
 * it, and the ADAPTER that reads the shape the first version of the wire wrote.
 *
 * ## Why it is its own object
 *
 * Because [ServiceCodec] owns the shape of a LINE, and the declaration is a shape the line
 * carries. Keeping both in one object made the codec of the line the owner of two contracts,
 * and the adapter of the declaration is one topic: how a declaration travels, what its digest
 * hashes, and which spellings of the first version it reads.
 *
 * ## Why it is an ADAPTER and not a second contract
 *
 * The first version of the wire wrote less than the declaration states: a boolean default
 * travelled as the text of the boolean, `required` was derived from the absence of a default,
 * and a description had no field. This object reads that shape and answers the declaration it
 * names — a boolean default is a [ParameterDefault.Flag] when its type is boolean and never the
 * text of a boolean; an absent `required` is the derivation the first version used; an absent
 * `defaultValue` is the absent declaration and `""` is the empty text. Writing back, a
 * declaration the first shape can state keeps that shape, so the wire keeps being the one the
 * first version reads.
 */
object ParameterContractCodec {

    /**
     * The JSON the conditionality travels in.
     *
     * It is the default instance and it is strict: a shape it does not know refuses the
     * declaration that carries it, because a condition read with a field ignored is a rule
     * nobody applied.
     */
    private val json: Json = Json

    /**
     * The shape [contract] travels as: an ARRAY of objects, one per parameter, in the order the
     * contract declares them.
     *
     * Each object carries the parameter's `name` and `type`; its `defaultValue` only when it
     * declares one, and its `choices` only when it has any. A parameter without a default is
     * one whose `defaultValue` is absent, so an absent `defaultValue` is a fact and not an
     * omission, and a default that is the empty text travels as `""` instead of being omitted.
     *
     * ## Why the first shape is written whenever it can say the declaration
     *
     * Because this is the shape the first version of the wire wrote, and a declaration that
     * version could state has to keep travelling in it: a boolean default travels as the text
     * of the boolean — the spelling the first version wrote and read — `required` is written
     * only when it is not the rule the first version derived (declaring no default required the
     * value), and `description` only when the declaration carries one. A declaration the first
     * shape says whole is therefore byte-for-byte the declaration it used to be.
     *
     * The two fields this build adds travel with it: `required` as a JSON boolean and
     * `description` as a JSON text, and the declarative constraints travel as a
     * `constraints` object only when the declaration declares any. A client of the first
     * version ignores the fields it does not know on the wire; a manifest that carries them is
     * a manifest of this build, because the manifest is a closed shape.
     */
    internal fun encode(contract: List<ParameterSpec>): JsonArray =
        JsonArray(contract.map { spec ->
            buildJsonObject {
                put("name", JsonPrimitive(spec.name))
                put("type", JsonPrimitive(spec.type))
                spec.defaultValue.textOrNull()?.let { put("defaultValue", JsonPrimitive(it)) }
                if (spec.choices.isNotEmpty()) {
                    put("choices", JsonArray(spec.choices.map { JsonPrimitive(it) }))
                }
                if (spec.required != (spec.defaultValue == ParameterDefault.Absent)) {
                    put("required", JsonPrimitive(spec.required))
                }
                spec.description?.let { put("description", JsonPrimitive(it)) }
                if (!spec.constraints.isEmpty) {
                    put("constraints", ParameterConstraintsWire.encode(spec.constraints))
                }
                spec.activeIf?.let { put("activeIf", conditionJson(it)) }
                spec.requiredIf?.let { put("requiredIf", conditionJson(it)) }
                val conditional = spec.defaultValue as? ParameterDefault.Conditional
                if (conditional != null) {
                    put(
                        "defaultWhen",
                        buildJsonObject {
                            put("condition", conditionJson(conditional.condition))
                            put("whenTrue", defaultJson(conditional.whenTrue))
                            put("whenFalse", defaultJson(conditional.whenFalse))
                        },
                    )
                }
            }
        })

    /**
     * The identity of [contract]: the SHA-256, in lowercase hexadecimal, of its declaration in
     * the order it declares it.
     *
     * ## What is hashed
     *
     * The UTF-8 bytes of a text in which every field says where it ends, so two declarations
     * that differ in anything —a name, a type, a default, a choice, the presence of a default,
     * the order of the parameters— never share the text:
     *
     * ```
     * <count>;  then, per parameter:  <field name> <field type> <default> <count of choices>; <field choice>...
     * ```
     *
     * where `<field x>` is the length of `x` in UTF-8 bytes, a colon and `x`, and `<default>`
     * is `-` when the parameter declares none and `<field default>` when it does. A length
     * starts with a digit and the absence is a dash, so an absent default and an empty one are
     * not the same text, and `["a,b"]` and `["a", "b"]` are not the same choices.
     *
     * The obligation, the description and the constraints travel after the choices, prefixed
     * by `!`, and ONLY when they say something the first version of the digest could not: a
     * `r`/`o` says the obligation when it differs from the rule the first version derived
     * (declaring no default required the value), a `-` says it does not, the description is
     * `-` when the declaration carries none and `<field description>` when it does, and the
     * constraints are `c` followed by the length-prefixed canonical text of the constraints
     * when they are declared. A declaration the first version could state keeps the text — and
     * therefore the digest — it had, so the manifests that were approved carry a digest this
     * build still names them with.
     *
     * The service names a described contract with this digest, and a client recomputes it to
     * know that the contract it received is the one the digest names.
     */
    internal fun digest(contract: List<ParameterSpec>): String {
        val text = StringBuilder()
        fun field(value: String) {
            text.append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
        }
        text.append(contract.size).append(';')
        for (spec in contract) {
            field(spec.name)
            field(spec.type)
            val defaultValue = spec.defaultValue.textOrNull()
            if (defaultValue == null) text.append('-') else field(defaultValue)
            text.append(spec.choices.size).append(';')
            spec.choices.forEach { field(it) }
            val derivedRequired = spec.defaultValue == ParameterDefault.Absent
            val conditional = spec.defaultValue as? ParameterDefault.Conditional
            if (spec.required != derivedRequired || spec.description != null ||
                !spec.constraints.isEmpty || conditional != null ||
                spec.activeIf != null || spec.requiredIf != null
            ) {
                text.append('!')
                if (spec.required != derivedRequired) {
                    text.append(if (spec.required) 'r' else 'o')
                } else {
                    text.append('-')
                }
                val description = spec.description
                if (description == null) text.append('-') else field(description)
                if (!spec.constraints.isEmpty) {
                    text.append('c')
                    field(spec.constraints.canonicalText())
                }
                if (conditional != null) {
                    text.append('w')
                    field(conditional.canonicalText())
                }
                spec.activeIf?.let {
                    text.append('i')
                    field(it.canonicalText())
                }
                spec.requiredIf?.let {
                    text.append('q')
                    field(it.canonicalText())
                }
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toString().toByteArray(Charsets.UTF_8))
        // The hex is written with the ROOT locale and not with the default one: the digest
        // travels in the protocol, and a locale whose digits are not ASCII would write a
        // digest that no other machine computes.
        return digest.joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }
    }

    /**
     * The declaration [element] is, read in the shape this codec writes, or null when it is not
     * that shape.
     *
     * ## What the shape admits
     *
     * The fields a declaration has always carried — `name`, `type`, `choices` and
     * `defaultValue` — and the fields this build adds: `required`, `description` and
     * `constraints`. The `constraints` object is closed too: its fields are `pattern`,
     * `minLength`, `maxLength`, `minimum`, `maximum`, `enum` and `format`, and the numbers
     * are JSON numbers rather than quoted texts. A field the shape does not name is not a field
     * a declaration carries, so the whole declaration is refused here instead of being read
     * with the field ignored.
     *
     * [requireTextPrimitives] selects the strict reading the approved manifest uses: a field
     * that carries a text has to be a JSON string. The wire reading is looser, because its
     * house rule is that a primitive is read as its text, and a type that is a number is
     * refused later by the service as a rule and not as a malformed line.
     */
    fun decodeParameterContract(
        element: JsonElement,
        requireTextPrimitives: Boolean = false,
    ): List<ParameterSpec>? {
        val entries = element as? JsonArray ?: return null
        val specs = mutableListOf<ParameterSpec>()
        for (entry in entries) {
            val spec = decodeParameterSpec(entry, requireTextPrimitives) ?: return null
            specs.add(spec)
        }
        return specs
    }

    /**
     * The parameter [element] is, read in the shape this codec writes, or null when it is not
     * that shape.
     *
     * The reading is the one [decodeParameterContract] documents: the same fields, the same
     * adapter for the first version of the wire and the same strictness selected by
     * [requireTextPrimitives].
     */
    fun decodeParameterSpec(
        element: JsonElement,
        requireTextPrimitives: Boolean = false,
    ): ParameterSpec? {
        val entry = element as? JsonObject ?: return null
        if (!DECLARATION_FIELDS.containsAll(entry.keys)) return null
        val name = textField(entry["name"], requireTextPrimitives)?.takeIf { it.isNotBlank() } ?: return null
        val type = textField(entry["type"], requireTextPrimitives)?.takeIf { it.isNotBlank() } ?: return null
        val choices = choicesField(entry["choices"], requireTextPrimitives) ?: return null
        val conditionality = try {
            readConditionality(entry)
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } ?: return null
        val defaultValue = defaultValueField(entry["defaultValue"], type, requireTextPrimitives) ?: return null
        // The obligation the first version derived is the one of a parameter that declares NO
        // default, and a conditional default IS a default: a parameter that chooses one is
        // not the parameter that has to be delivered.
        val declaresNoDefault = defaultValue == ParameterDefault.Absent && conditionality.defaultWhen == null
        val required = requiredField(entry["required"], declaresNoDefault) ?: return null
        val descriptionElement = entry["description"]
        val description = when {
            descriptionElement == null || descriptionElement is JsonNull -> null
            else -> textField(descriptionElement, requireTextPrimitives) ?: return null
        }
        val constraints = ParameterConstraintsWire.decode(entry["constraints"], requireTextPrimitives) ?: return null
        return ParameterSpec(
            name = name,
            type = type,
            defaultValue = conditionality.defaultWhen ?: defaultValue,
            choices = choices,
            required = required,
            description = description,
            constraints = constraints,
            activeIf = conditionality.activeIf,
            requiredIf = conditionality.requiredIf,
        )
    }

    /** The fields a declaration travels with, and no others. */
    private val DECLARATION_FIELDS: Set<String> =
        setOf(
            "name",
            "type",
            "defaultValue",
            "choices",
            "required",
            "description",
            "constraints",
            "activeIf",
            "requiredIf",
            "defaultWhen",
        )

    /**
     * The name of the boolean type on the wire.
     *
     * It is a literal and not the constant of the DSL because this module does not depend on
     * the scripting API, and it is the wire's name and not a rule of the domain: the adapter
     * reads the legacy spelling of a boolean default by it, and it is the only place the name
     * is interpreted.
     */
    private const val BOOLEAN_TYPE_NAME: String = "boolean"

    /** The text [element] carries, or null when it carries none or is not a text it admits. */
    /**
     * The conditionality the declaration carries, as the wire states it.
     */
    private class Conditionality(
        val activeIf: ParameterCondition?,
        val requiredIf: ParameterCondition?,
        val defaultWhen: ParameterDefault.Conditional?,
    )

    /**
     * The conditionality the declaration [entry] carries, or null when it carries two defaults
     * at once.
     *
     * The shape is closed: the condition is the polymorphic form of the typed expression, and
     * a shape this build does not read refuses the whole declaration instead of being read
     * with the field ignored.
     */
    private fun readConditionality(entry: JsonObject): Conditionality? {
        val activeIf = readCondition(entry["activeIf"])
        val requiredIf = readCondition(entry["requiredIf"])
        val defaultWhen = readDefaultWhen(entry["defaultWhen"])
        val declared = entry["defaultValue"]
        val hasDefault = declared != null && declared !is JsonNull
        if (hasDefault && defaultWhen != null) return null
        return Conditionality(activeIf, requiredIf, defaultWhen)
    }

    /**
     * The condition [element] carries, or null when it carries none.
     *
     * @throws SerializationException when the element carries a shape this build does not read
     */
    private fun readCondition(element: JsonElement?): ParameterCondition? {
        if (element == null || element is JsonNull) return null
        return json.decodeFromJsonElement(serializer<ParameterCondition>(), element)
    }

    /**
     * The conditional default [element] carries, or null when it carries none.
     *
     * @throws SerializationException when the element carries a shape this build does not read
     */
    private fun readDefaultWhen(element: JsonElement?): ParameterDefault.Conditional? {
        if (element == null || element is JsonNull) return null
        val entry = element as? JsonObject
            ?: throw SerializationException("the conditional default is not an object")
        val condition = readCondition(entry["condition"])
            ?: throw SerializationException("the conditional default carries no condition")
        val whenTrue = readDefault(entry["whenTrue"])
            ?: throw SerializationException("the conditional default carries no true branch")
        val whenFalse = readDefault(entry["whenFalse"])
            ?: throw SerializationException("the conditional default carries no false branch")
        return ParameterDefault.Conditional(condition, whenTrue, whenFalse)
    }

    /**
     * The default [element] carries, or null when it carries none.
     *
     * @throws SerializationException when the element carries a shape this build does not read
     */
    private fun readDefault(element: JsonElement?): ParameterDefault? {
        if (element == null || element is JsonNull) return null
        return json.decodeFromJsonElement(serializer<ParameterDefault>(), element)
    }

    /**
     * The condition as the JSON that carries it.
     */
    private fun conditionJson(condition: ParameterCondition): JsonElement =
        json.encodeToJsonElement(serializer<ParameterCondition>(), condition)

    /**
     * The default as the JSON that carries it.
     */
    private fun defaultJson(default: ParameterDefault): JsonElement =
        json.encodeToJsonElement(serializer<ParameterDefault>(), default)

    private fun textField(element: JsonElement?, requireTextPrimitives: Boolean): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (requireTextPrimitives && !primitive.isString) return null
        return primitive.contentOrNull
    }

    /** The closed set [element] declares, or null when it is not a list of non-blank texts. */
    private fun choicesField(element: JsonElement?, requireTextPrimitives: Boolean): List<String>? {
        if (element == null) return emptyList()
        val entries = element as? JsonArray ?: return null
        val choices = mutableListOf<String>()
        for (choice in entries) {
            choices.add(textField(choice, requireTextPrimitives)?.takeIf { it.isNotBlank() } ?: return null)
        }
        return choices
    }

    /**
     * The default [element] declares for a parameter of [type], or null when it is not a shape
     * the adapter reads.
     *
     * An absent field and a JSON `null` are the ABSENT declaration: the first version wrote no
     * field when the parameter declared none, and a nullable field travels as `null`. The empty
     * text is the EMPTY text and never the absent declaration. A text on a boolean parameter is
     * read as the flag it spells — the legacy spelling the first version wrote — and a JSON
     * boolean is read as the flag it is and never as the text of it; a JSON boolean on a type
     * that is not boolean is refused rather than reinterpreted as a text.
     */
    private fun defaultValueField(
        element: JsonElement?,
        type: String,
        requireTextPrimitives: Boolean,
    ): ParameterDefault? {
        if (element == null || element is JsonNull) return ParameterDefault.Absent
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) {
            val value = primitive.content
            return if (type == BOOLEAN_TYPE_NAME && (value == "true" || value == "false")) {
                ParameterDefault.Flag(value == "true")
            } else {
                ParameterDefault.Text(value)
            }
        }
        if (requireTextPrimitives) return null
        val value = primitive.content
        if (value == "true" || value == "false") {
            return if (type == BOOLEAN_TYPE_NAME) ParameterDefault.Flag(value == "true") else null
        }
        return ParameterDefault.Text(value)
    }

    /**
     * The obligation [element] declares, the derivation of the first version when the field is
     * absent, or null when the field is present and is not a JSON boolean.
     */
    private fun requiredField(element: JsonElement?, declaresNoDefault: Boolean): Boolean? {
        if (element == null) return declaresNoDefault
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }
}
