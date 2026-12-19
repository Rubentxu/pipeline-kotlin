package dev.rubentxu.pipeline.v2.dsl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * The decision a JSON Schema 2020-12 document takes about a submission, read over the SUBSET
 * of the vocabulary the projection of a declaration emits.
 *
 * ## Why the subset
 *
 * Because the conditional obligation is what is under trial: the projection emits `if`,
 * `then`, `else`, `allOf`, `required`, `properties`, `const` and `not`, and every one
 * of them is read exactly as the 2020-12 dialect defines it. The rest of the document — the
 * types, the closed sets, the patterns and the names — is the part the engine checks with its
 * OWN rules, and the rows of the parity speak about the conditional obligation only, so the
 * declarations they use declare no constraint.
 */
internal object ConditionalSchemaDecision {

    /**
     * Whether the submission satisfies the document.
     */
    fun accepts(document: JsonObject, submission: Map<String, String>): Boolean =
        satisfies(document, submission)

    /**
     * Whether the submission satisfies the schema.
     */
    private fun satisfies(schema: JsonObject, submission: Map<String, String>): Boolean {
        val required = schema["required"] as? JsonArray
        if (required != null) {
            for (element in required) {
                if (element.jsonPrimitive.content !in submission) return false
            }
        }
        val properties = schema["properties"] as? JsonObject
        if (properties != null && !propertiesSatisfied(properties, submission)) return false
        val negation = schema["not"] as? JsonObject
        if (negation != null && satisfies(negation, submission)) return false
        val condition = schema["if"] as? JsonObject
        if (condition != null && !branchSatisfied(condition, schema, submission)) return false
        val allOf = schema["allOf"] as? JsonArray
        if (allOf != null) {
            for (element in allOf) {
                val entry = element as? JsonObject ?: continue
                if (!satisfies(entry, submission)) return false
            }
        }
        return true
    }

    /**
     * Whether the properties the schema declares hold for the submission.
     */
    private fun propertiesSatisfied(
        properties: JsonObject,
        submission: Map<String, String>,
    ): Boolean {
        for ((name, property) in properties) {
            val value = submission[name] ?: continue
            val propertySchema = property as? JsonObject ?: continue
            if (!propertySatisfied(propertySchema, value)) return false
        }
        return true
    }

    /**
     * Whether the value holds the property the schema declares.
     */
    private fun propertySatisfied(property: JsonObject, value: String): Boolean {
        val constant = property["const"] as? JsonPrimitive
        if (constant != null && constant.content != value) return false
        val negation = property["not"] as? JsonObject
        if (negation != null) {
            val inner = negation["const"] as? JsonPrimitive
            if (inner != null && inner.content == value) return false
        }
        return true
    }

    /**
     * Whether the branch of the conditional the submission falls into holds.
     */
    private fun branchSatisfied(
        condition: JsonObject,
        schema: JsonObject,
        submission: Map<String, String>,
    ): Boolean {
        val branch = if (satisfies(condition, submission)) schema["then"] else schema["else"]
        val branchSchema = branch as? JsonObject ?: return true
        return satisfies(branchSchema, submission)
    }
}
