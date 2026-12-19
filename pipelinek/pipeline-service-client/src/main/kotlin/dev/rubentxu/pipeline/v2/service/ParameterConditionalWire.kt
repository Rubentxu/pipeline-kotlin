package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * The conditionality of a declaration, as the wire states it.
 *
 * ## Why it has its own codec
 *
 * Because the conditionality is a CLOSED shape of its own: the condition is the polymorphic
 * form of the typed expression, and a shape this build does not read refuses the whole
 * declaration instead of being read with the field ignored.
 */
internal class ParameterConditionality(
    val activeIf: ParameterCondition?,
    val requiredIf: ParameterCondition?,
    val defaultWhen: ParameterDefault.Conditional?,
)

/**
 * The reading and the writing of the conditionality of a declaration on the wire.
 */
internal object ParameterConditionalWire {

    /**
     * The JSON the conditionality travels in.
     *
     * It is the default instance and it is strict: a shape it does not know refuses the
     * declaration that carries it, because a condition read with a field ignored is a rule
     * nobody applied.
     */
    private val json: Json = Json

    /**
     * The conditionality the declaration [entry] carries, or null when it carries two defaults
     * at once.
     */
    fun readConditionality(entry: JsonObject): ParameterConditionality? {
        val activeIf = readCondition(entry["activeIf"])
        val requiredIf = readCondition(entry["requiredIf"])
        val defaultWhen = readDefaultWhen(entry["defaultWhen"])
        val declared = entry["defaultValue"]
        val hasDefault = declared != null && declared !is JsonNull
        if (hasDefault && defaultWhen != null) return null
        return ParameterConditionality(activeIf, requiredIf, defaultWhen)
    }

    /**
     * The condition [element] carries, or null when it carries none.
     *
     * @throws SerializationException when the element carries a shape this build does not read
     */
    fun readCondition(element: JsonElement?): ParameterCondition? {
        if (element == null || element is JsonNull) return null
        return json.decodeFromJsonElement(serializer<ParameterCondition>(), element)
    }

    /**
     * The conditional default [element] carries, or null when it carries none.
     *
     * @throws SerializationException when the element carries a shape this build does not read
     */
    fun readDefaultWhen(element: JsonElement?): ParameterDefault.Conditional? {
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
    fun readDefault(element: JsonElement?): ParameterDefault? {
        if (element == null || element is JsonNull) return null
        return json.decodeFromJsonElement(serializer<ParameterDefault>(), element)
    }

    /**
     * The condition as the JSON that carries it.
     */
    fun conditionJson(condition: ParameterCondition): JsonElement =
        json.encodeToJsonElement(serializer<ParameterCondition>(), condition)

    /**
     * The default as the JSON that carries it.
     */
    fun defaultJson(default: ParameterDefault): JsonElement =
        json.encodeToJsonElement(serializer<ParameterDefault>(), default)
}
