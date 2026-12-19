package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.dsl.FormDescription
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What ONE prompt says, and the flat line the operator reads before typing the value.
 *
 * ## Where a prompt comes from
 *
 * From the DESCRIPTOR the engine publishes — the JSON Schema document of the declaration with
 * its `x-pipelinek-*` sections — and from nowhere else. The name, the explanation and the
 * texts the parameter accepts are read OUT of that document, so a prompt cannot say
 * something the descriptor does not say, and a descriptor that changes its wording changes
 * the prompt with it.
 *
 * ## What a prompt does NOT carry
 *
 * The obligation. The session asks for a parameter because the JUDGE demands it, and the
 * judge is the only authority that knows whether the obligation holds over the values the
 * run carries so far. A prompt that carried an obligation of its own could disagree with
 * the judge about the very parameter it is asking for.
 *
 * ## What a prompt does not carry either: the OPTIONS
 *
 * A parameter that takes its texts from a provider carries a REFERENCE to that provider in
 * the descriptor, never the texts the provider offers. The prompt therefore names no
 * options: it would offer a set that nobody can resolve.
 */
internal data class ParameterPrompt(
    /** The name of the parameter. */
    val name: String,
    /** The short text the descriptor gives the field, when it gives one. */
    val label: String? = null,
    /** The explanation the descriptor gives the parameter, when it gives one. */
    val description: String? = null,
    /** The texts the parameter accepts, when the descriptor names a closed set. */
    val texts: List<String> = emptyList(),
    /** The widget the descriptor names for the field, when it names one. */
    val widget: String? = null,
) {
    /**
     * The flat line the operator reads.
     *
     * The name comes first because it is what the operator would write as `--param <name>=…`,
     * the explanation follows because it says what the value is FOR, and the accepted texts
     * come last because they say what may be typed.
     */
    fun line(): String = buildString {
        append(name)
        label?.let { append(" (").append(it).append(")") }
        description?.let { append(": ").append(it) }
        if (texts.isNotEmpty()) {
            append(" [one of: ").append(texts.joinToString(", ")).append("]")
        }
    }
}

/**
 * The prompts a descriptor carries.
 *
 * ## Why the ORDER is the descriptor's
 *
 * The properties of the descriptor are written in the order of the declaration, and the
 * session asks in the order the judge demands. Reading the order from the descriptor and
 * not from a list of its own means the prompts cannot drift from the contract they offer.
 */
internal object ParameterPrompts {

    /**
     * The prompts [descriptor] carries, in the order of its properties.
     */
    fun of(descriptor: JsonObject): List<ParameterPrompt> {
        val properties = descriptor["properties"] as? JsonObject ?: return emptyList()
        val fields = formFields(descriptor)
        return properties.map { (name, element) ->
            val property = element as? JsonObject
            val field = fields[name]
            ParameterPrompt(
                name = name,
                label = field?.text("label"),
                description = property?.text("description"),
                texts = property?.texts("enum").orEmpty(),
                widget = field?.text("widget"),
            )
        }
    }

    /**
     * The fields the form section of the descriptor carries, by the name of the parameter
     * they present.
     *
     * The section is OPTIONAL: a descriptor without it carries no field, and a prompt falls
     * back to what the values section says. The fields are gathered from the pages, from
     * the groups and from the fields the section declares, in that order, and the FIRST
     * field that names a parameter wins.
     */
    private fun formFields(descriptor: JsonObject): Map<String, JsonObject> {
        val form = descriptor[FormDescription.DECLARED_FORM] as? JsonObject ?: return emptyMap()
        val fields = LinkedHashMap<String, JsonObject>()
        (form["pages"] as? JsonArray)?.forEach page@{ element ->
            val page = element as? JsonObject ?: return@page
            (page["groups"] as? JsonArray)?.forEach group@{ groupElement ->
                val group = groupElement as? JsonObject ?: return@group
                putFields(group["fields"] as? JsonArray, fields)
            }
            putFields(page["fields"] as? JsonArray, fields)
        }
        (form["groups"] as? JsonArray)?.forEach group@{ element ->
            val group = element as? JsonObject ?: return@group
            putFields(group["fields"] as? JsonArray, fields)
        }
        putFields(form["fields"] as? JsonArray, fields)
        return fields
    }

    /**
     * The fields of [list] in the map of the fields of the descriptor, by parameter name.
     */
    private fun putFields(list: JsonArray?, into: MutableMap<String, JsonObject>) {
        list?.forEach field@{ element ->
            val field = element as? JsonObject ?: return@field
            val name = field.text("name") ?: return@field
            into.putIfAbsent(name, field)
        }
    }

    /** The text [key] holds, when it holds a text. */
    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The texts [key] holds, when it holds a list of texts. */
    private fun JsonObject.texts(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
}
