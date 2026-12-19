package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The declarative constraints a parameter places on the text a caller delivers.
 *
 * ## What this is
 *
 * Rules carried as DATA and never as code: the declaration travels between client, service and
 * child, and a rule that carried a lambda could not be serialized, digested or checked by
 * another runtime. Each field names one constraint family the product knows — a bounded regular
 * expression ([pattern]), a text length range ([minLength], [maxLength]), an integer range
 * ([minimum], [maximum]), a closed set of accepted texts ([allowedValues]) and a named bounded
 * format ([format]).
 *
 * ## What this is NOT
 *
 * It does not interpret a constraint, judge a declaration or check a value: those decisions
 * belong to the validator of the parameter channel, which is the one owner of the rules. This
 * type carries the rules so they can be projected, serialized and checked against.
 *
 * ## Empty and absent
 *
 * [NONE] states that the parameter declares no constraint; it is not the empty text and not a
 * rule that matches nothing. A declaration that carries [NONE] is indistinguishable from a
 * declaration written before constraints existed, in its meaning and in its canonical texts.
 */
@Serializable
data class ParameterConstraints(
    /** The bounded regular expression the value matches in full; null declares none. */
    val pattern: String? = null,
    /** The smallest number of Unicode code points the value may have; null declares none. */
    val minLength: Int? = null,
    /** The largest number of Unicode code points the value may have; null declares none. */
    val maxLength: Int? = null,
    /** The smallest integer a base-ten numeric text may name; null declares none. */
    val minimum: Long? = null,
    /** The largest integer a base-ten numeric text may name; null declares none. */
    val maximum: Long? = null,
    /** The closed set of texts the value belongs to; null declares no closed set. */
    @SerialName("enum")
    val allowedValues: List<String>? = null,
    /** The named bounded format the value satisfies; null declares none. */
    val format: ParameterFormat? = null,
) {
    /** Whether this declaration states no constraint at all. */
    val isEmpty: Boolean
        get() = pattern == null && minLength == null && maxLength == null &&
            minimum == null && maximum == null && allowedValues == null && format == null

    /**
     * The canonical text of these constraints, used to name a declaration by digest.
     *
     * Two declarations whose constraints differ in any field — a bound, a pattern, a format,
     * the presence of a closed set or its order — never share the text. The empty constraints
     * answer the empty text, so a declaration without constraints keeps the canonical texts it
     * had before constraints existed.
     */
    fun canonicalText(): String {
        if (isEmpty) return ""
        val text = StringBuilder()
        appendField(text, "pattern", pattern)
        appendField(text, "minLength", minLength?.toString())
        appendField(text, "maxLength", maxLength?.toString())
        appendField(text, "minimum", minimum?.toString())
        appendField(text, "maximum", maximum?.toString())
        appendField(text, "enum", allowedValues?.let { texts -> listText(texts) })
        appendField(text, "format", format?.wireName)
        return text.toString()
    }

    private fun appendField(text: StringBuilder, name: String, value: String?) {
        text.append(name)
        if (value == null) {
            text.append('-')
        } else {
            text.append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
        }
    }

    private fun listText(values: List<String>): String = buildString {
        append(values.size).append(';')
        for (value in values) {
            append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
        }
    }

    /** The constant declaration that carries no constraint at all. */
    companion object {
        /** The declaration that states no constraints. */
        val NONE: ParameterConstraints = ParameterConstraints()
    }
}
