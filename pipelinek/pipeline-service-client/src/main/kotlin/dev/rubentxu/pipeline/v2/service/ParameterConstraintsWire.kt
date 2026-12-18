package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterFormat
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * The declarative constraints of a declaration on the wire: the object they travel as and the
 * closed reading of that object.
 *
 * The wire shape is flat and mirrors the JSON Schema names the projection publishes: `pattern`,
 * `minLength`, `maxLength`, `minimum`, `maximum`, `enum` and `format`. The numbers are JSON
 * numbers rather than quoted texts, and a field the shape does not name refuses the whole
 * object instead of being read and ignored.
 */
internal object ParameterConstraintsWire {

    /** The fields a constraints object travels with, and no others. */
    private val FIELDS: Set<String> =
        setOf("pattern", "minLength", "maxLength", "minimum", "maximum", "enum", "format")

    /** The object [constraints] travels as; every declared field is written. */
    fun encode(constraints: ParameterConstraints): JsonObject = buildJsonObject {
        constraints.pattern?.let { put("pattern", JsonPrimitive(it)) }
        constraints.minLength?.let { put("minLength", JsonPrimitive(it)) }
        constraints.maxLength?.let { put("maxLength", JsonPrimitive(it)) }
        constraints.minimum?.let { put("minimum", JsonPrimitive(it)) }
        constraints.maximum?.let { put("maximum", JsonPrimitive(it)) }
        constraints.allowedValues?.let { values ->
            put("enum", JsonArray(values.map { JsonPrimitive(it) }))
        }
        constraints.format?.let { put("format", JsonPrimitive(it.wireName)) }
    }

    /**
     * The constraints [element] declares, [ParameterConstraints.NONE] when the field is absent
     * or `null`, or null when the object is not a shape this build reads.
     *
     * [requireTextPrimitives] selects the strict reading the approved manifest uses: a field
     * that carries a text has to be a JSON string. The wire reading is looser, because its
     * house rule is that a primitive is read as its text.
     */
    fun decode(element: JsonElement?, requireTextPrimitives: Boolean): ParameterConstraints? {
        if (element == null || element is JsonNull) return ParameterConstraints.NONE
        val entry = element as? JsonObject ?: return null
        if (!FIELDS.containsAll(entry.keys)) return null
        return Reader(entry, requireTextPrimitives).read()
    }

    /** Reads each declared field of one constraints object, remembering the first refusal. */
    private class Reader(
        private val entry: JsonObject,
        private val requireTextPrimitives: Boolean,
    ) {
        private var broken = false

        fun read(): ParameterConstraints? {
            val pattern = text("pattern")
            val minLength = integer("minLength")
            val maxLength = integer("maxLength")
            val minimum = long("minimum")
            val maximum = long("maximum")
            val allowedValues = enumValues()
            val format = format()
            if (broken) return null
            return ParameterConstraints(
                pattern = pattern,
                minLength = minLength,
                maxLength = maxLength,
                minimum = minimum,
                maximum = maximum,
                allowedValues = allowedValues,
                format = format,
            )
        }

        private fun present(key: String): JsonElement? = entry[key]?.takeIf { it !is JsonNull }

        private fun text(key: String): String? {
            val element = present(key) ?: return null
            val primitive = element as? JsonPrimitive
            if (primitive == null || (requireTextPrimitives && !primitive.isString)) {
                broken = true
                return null
            }
            return primitive.contentOrNull
        }

        private fun integer(key: String): Int? {
            val element = present(key) ?: return null
            val value = number(element)?.toIntOrNull()
            if (value == null) broken = true
            return value
        }

        private fun long(key: String): Long? {
            val element = present(key) ?: return null
            val value = number(element)?.toLongOrNull()
            if (value == null) broken = true
            return value
        }

        private fun number(element: JsonElement): String? {
            val primitive = element as? JsonPrimitive ?: return null
            return if (primitive.isString) null else primitive.content
        }

        private fun enumValues(): List<String>? {
            val element = present("enum") ?: return null
            val entries = element as? JsonArray
            if (entries == null) {
                broken = true
                return null
            }
            val values = ArrayList<String>(entries.size)
            for (entryValue in entries) {
                val primitive = entryValue as? JsonPrimitive
                if (primitive == null || (requireTextPrimitives && !primitive.isString)) {
                    broken = true
                    return null
                }
                val value = primitive.contentOrNull?.takeIf { it.isNotBlank() }
                if (value == null) {
                    broken = true
                    return null
                }
                values.add(value)
            }
            return values
        }

        private fun format(): ParameterFormat? {
            val element = present("format") ?: return null
            val primitive = element as? JsonPrimitive
            if (primitive == null || (requireTextPrimitives && !primitive.isString)) {
                broken = true
                return null
            }
            val name = primitive.contentOrNull
            val format = ParameterFormat.entries.firstOrNull { it.wireName == name }
            if (format == null) broken = true
            return format
        }
    }
}
