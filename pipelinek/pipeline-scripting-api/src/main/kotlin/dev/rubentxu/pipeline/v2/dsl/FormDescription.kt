package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FormDescriptor
import dev.rubentxu.pipeline.v2.domain.FormField
import dev.rubentxu.pipeline.v2.domain.FormGroup
import dev.rubentxu.pipeline.v2.domain.FormPage
import dev.rubentxu.pipeline.v2.domain.FormWidget
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The projection of the presentation a pipeline declares into the UI schema a consumer draws
 * the form from.
 *
 * ## What the document is
 *
 * A versioned document that says where each field sits, what it is called, how it is edited
 * and when it is shown. It is the SECTION of the descriptor, and the descriptor is the JSON
 * Schema of the values beside it: the values section says which values are accepted, and this
 * one says how they are offered.
 *
 * ## What it does NOT decide
 *
 * The obligation of a field is carried as the facts the engine applies it from, not as an
 * answer: a field carries `required` when the declaration says the parameter is required and
 * no condition suspends that obligation, and it carries the conditions that do suspend it. A
 * field that carries `required` and no `requiredWhen` is required while it is visible, which
 * is the conjunction the engine applies and not a second rule about it.
 *
 * The VISIBILITY of a field is the activity condition of its parameter, read from the
 * declaration and written in the same spelling the conditional keyword of the values section
 * uses, so the two sections cannot describe two different conditions.
 */
object FormDescription {

    /**
     * The version of the UI schema this build writes.
     *
     * It is written in the document itself, so a consumer that reads the document knows which
     * rules it is written against without having to ask.
     */
    const val UI_SCHEMA: String = "pipelinek.form-ui/1"

    /**
     * The keyword that carries the UI schema inside the descriptor.
     *
     * The name follows the vendor extension convention (`x-`), so a standard reader treats the
     * value as an annotation it ignores instead of applying a rule this product never meant it
     * to apply.
     */
    const val DECLARED_FORM: String = "x-pipelinek-form"

    /**
     * The UI schema of [form] over the values of [declaration], or null when the pipeline
     * declares no form.
     *
     * A pipeline that declares no form is described by its values alone, and the descriptor
     * without this section is the one every consumer already reads.
     *
     * @param declaration the parameters the form shows, read for the types, the obligations and
     *   the conditions the projection carries
     * @param form the presentation the pipeline declares, or null when it declares none
     */
    fun uiSchemaOf(declaration: List<ParameterSpec>, form: FormDescriptor?): JsonObject? {
        if (form == null) return null
        val declared = declaration.associateBy { it.name }
        return buildJsonObject {
            put("schema", JsonPrimitive(UI_SCHEMA))
            put("pages", JsonArray(form.pages.map { pageOf(it, declared) }))
            put("groups", JsonArray(form.groups.map { groupOf(it, declared) }))
            put("fields", JsonArray(form.fields.map { fieldOf(it, declared) }))
        }
    }

    /**
     * Whether a field edited with [widget] can hold a value of [type].
     *
     * Delegates to the single compatibility rule enforced when a form is declared, so manifest
     * readers that describe a form and the DSL that accepts it cannot disagree about which
     * widgets a parameter type can honour. A type this product does not know honours no widget.
     */
    fun honoursWidget(type: String, widget: FormWidget): Boolean = FormRules.honours(type, widget)

    private fun pageOf(page: FormPage, declared: Map<String, ParameterSpec>): JsonObject =
        buildJsonObject {
            put("id", JsonPrimitive(page.id))
            page.title?.let { put("title", JsonPrimitive(it)) }
            put("groups", JsonArray(page.groups.map { groupOf(it, declared) }))
            put("fields", JsonArray(page.fields.map { fieldOf(it, declared) }))
        }

    private fun groupOf(group: FormGroup, declared: Map<String, ParameterSpec>): JsonObject =
        buildJsonObject {
            put("id", JsonPrimitive(group.id))
            group.title?.let { put("title", JsonPrimitive(it)) }
            put("fields", JsonArray(group.fields.map { fieldOf(it, declared) }))
        }

    private fun fieldOf(field: FormField, declared: Map<String, ParameterSpec>): JsonObject =
        buildJsonObject {
            put("name", JsonPrimitive(field.name))
            field.label?.let { put("label", JsonPrimitive(it)) }
            put("widget", JsonPrimitive(widgetNameOf(field, declared)))
            val spec = declared[field.name]
            if (spec != null) {
                if (spec.required && spec.requiredIf == null) {
                    put("required", JsonPrimitive(true))
                }
                if (spec.required) {
                    spec.requiredIf?.let { put("requiredWhen", ConditionalProjection.conditionJson(it)) }
                }
                spec.activeIf?.let { put("visibleWhen", ConditionalProjection.conditionJson(it)) }
            }
        }

    /**
     * The name the widget is written under: the one the field declares, or the one the type of
     * the parameter implies.
     */
    private fun widgetNameOf(field: FormField, declared: Map<String, ParameterSpec>): String {
        val widget = field.widget
            ?: declared[field.name]?.let { FormRules.impliedWidget(it.type) }
            ?: FormWidget.TEXT
        return widget.name.lowercase()
    }
}
