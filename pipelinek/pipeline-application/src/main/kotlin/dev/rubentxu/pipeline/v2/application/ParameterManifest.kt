package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.FormWidget
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.dsl.FormDescription
import dev.rubentxu.pipeline.v2.service.ParameterContractCodec
import dev.rubentxu.pipeline.v2.service.ServiceCodec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.serializer
import java.nio.file.Path

/** The text [field] carries, or null when it carries no text. */
private fun JsonObject.text(field: String): String? =
    (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The manifest an operator approves for a script: the declaration of its parameters, bound to
 * the bytes of the script it was taken from.
 *
 * ## What a manifest is
 *
 * A JSON document that sits next to the script, as `<script>.parameters.json`, with exactly
 * five fields, and optionally a sixth, `form`, that presents the declaration as a guided
 * form:
 *
 * ```json
 * {
 *   "schema": "pipelinek.parameter-manifest/1",
 *   "scriptSha256": "<SHA-256 of the script's bytes>",
 *   "contract": [ { "name": "target", "type": "string" }, ... ],
 *   "contractSha256": "<the digest ServiceCodec.parameterContractDigest names the contract with>",
 *   "engineVersion": "<the version of the engine that wrote the manifest>"
 * }
 * ```
 *
 * `pipelinek validate --parameter-manifest <script>` writes it, after compiling the script on
 * the operator's side; the service reads it and never compiles anything to describe a script.
 *
 * ## Why it is a closed shape
 *
 * Because a field this build does not know is a field whose meaning nobody approved: a manifest
 * that carried one is refused as unreadable, and not read with the field ignored. The same holds
 * for every parameter of the contract. The one agreed extension is the presentation: judged
 * under closed keys of its own, it stands beside the contract and never inside it, so the
 * digest that names the executable declaration is the same with it and without it, and a change
 * to the declaration is detected by that digest either way.
 *
 * ## Why the engine names ITSELF in it
 *
 * Because the declaration is read by something that did not write it, and the reader has to know
 * which engine produced the declaration it is about to admit. A manifest that named no engine
 * would leave that link pending, and a pending link is a link nobody may rely on: the version
 * of the engine is the one fact that says what the declaration means.
 *
 * ## What it does not carry
 *
 * The script. The manifest is the declaration and two digests, so nothing of the script's body
 * —a literal, a credential written in it— reaches the document a client is described from.
 */
internal object ParameterManifest {

    /** The schema of the document this build writes and reads. */
    const val SCHEMA: String = "pipelinek.parameter-manifest/1"

    /** What the name of a script is followed by to name its manifest. */
    const val SUFFIX: String = ".parameters.json"

    /** The largest manifest this build reads: a declaration is a form, not a file of data. */
    const val MAX_BYTES: Long = 1L shl 20

    /**
     * The manifest of [contract], approved for the script whose bytes have [scriptSha256].
     *
     * [form] is the guided presentation of the same declaration, or null for the flat
     * manifest: it is written beside the contract and is never part of its digest.
     */
    fun encode(
        scriptSha256: String,
        contract: List<ParameterSpec>,
        engineVersion: String,
        form: JsonObject? = null,
    ): String {
        val document = buildJsonObject {
            put(FIELD_SCHEMA, JsonPrimitive(SCHEMA))
            put(FIELD_SCRIPT, JsonPrimitive(scriptSha256))
            put(FIELD_CONTRACT, ServiceCodec.encodeParameterContract(contract))
            put(FIELD_CONTRACT_DIGEST, JsonPrimitive(ServiceCodec.parameterContractDigest(contract)))
            put(FIELD_ENGINE_VERSION, JsonPrimitive(engineVersion))
            form?.let { put(FIELD_FORM, it) }
        }
        return PRETTY.encodeToString(JsonObject.serializer(), document)
    }

    /**
     * The manifest [text] is, or why it is none.
     *
     * The reading checks the manifest shape and, when a `form` is present, its structure and
     * widget-to-type compatibility against the contract via [FormDescription.honoursWidget].
     * It does NOT approve or validate execution: verifying that the contract matches its digest
     * and the script's bytes, checking [dev.rubentxu.pipeline.v2.dsl.RunInputs.declarationRefusal]
     * and validating concrete parameter values for a run are the business of describing and
     * execution admission respectively.
     */
    fun read(text: String): ParameterManifestReading {
        val document = try {
            Json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            return ParameterManifestReading.Unreadable("the manifest is not a JSON document")
        } catch (_: IllegalArgumentException) {
            return ParameterManifestReading.Unreadable("the manifest is not a JSON document")
        }
        val fields = document as? JsonObject
            ?: return ParameterManifestReading.Unreadable("the manifest is not a JSON object")
        if (fields.keys != FIELDS && fields.keys != FIELDS_FORM) {
            return ParameterManifestReading.Unreadable(
                "the manifest carries the fields ${fields.keys.sorted()}, and a manifest carries " +
                    "exactly ${FIELDS.sorted()} and optionally '$FIELD_FORM'",
            )
        }
        val schema = fields.text(FIELD_SCHEMA)
        if (schema != SCHEMA) {
            return ParameterManifestReading.Unreadable(
                "the manifest is of the schema '$schema', and this build reads '$SCHEMA'",
            )
        }
        val scriptSha256 = fields.digest(FIELD_SCRIPT)
            ?: return ParameterManifestReading.Unreadable("'$FIELD_SCRIPT' is not a SHA-256 in lowercase hexadecimal")
        val contractSha256 = fields.digest(FIELD_CONTRACT_DIGEST)
            ?: return ParameterManifestReading.Unreadable(
                "'$FIELD_CONTRACT_DIGEST' is not a SHA-256 in lowercase hexadecimal",
            )
        val engineVersion = fields.text(FIELD_ENGINE_VERSION)?.takeIf { it.isNotBlank() }
            ?: return ParameterManifestReading.Unreadable(
                "'$FIELD_ENGINE_VERSION' is not the version of the engine that wrote the manifest",
            )
        val entries = fields[FIELD_CONTRACT] as? JsonArray
            ?: return ParameterManifestReading.Unreadable("'$FIELD_CONTRACT' is not a list of parameters")
        val contract = ArrayList<ParameterSpec>(entries.size)
        for ((position, entry) in entries.withIndex()) {
            val spec = ParameterContractCodec.decodeParameterSpec(entry, requireTextPrimitives = true)
            contract += spec ?: return ParameterManifestReading.Unreadable(
                "the parameter at position $position of '$FIELD_CONTRACT' is not one this build reads: " +
                    "a parameter carries a 'name' and a 'type' that are not blank, maybe a " +
                    "'defaultValue', 'choices' and a 'description' that are texts, maybe a " +
                    "'required' that is a boolean, maybe a 'constraints' object with the fields " +
                    "'pattern', 'minLength', 'maxLength', 'minimum', 'maximum', 'enum' and " +
                    "'format', and no field this build does not know",
            )
        }
        val form = when (val element = fields[FIELD_FORM]) {
            null -> null
            is JsonObject -> when (val refusal = FormPresentationJudgment.refusalOf(element, contract)) {
                null -> element
                else -> return ParameterManifestReading.Unreadable(refusal)
            }
            else -> return ParameterManifestReading.Unreadable("'$FIELD_FORM' is not a presentation document")
        }
        return ParameterManifestReading.Read(
            ApprovedParameterManifest(scriptSha256, contract, contractSha256, engineVersion, form),
        )
    }

    /**
     * The SHA-256 of the bytes of [script], in lowercase hexadecimal.
     *
     * Read in blocks, so a script is never held whole to be digested.
     *
     * @throws java.io.IOException when the script cannot be read.
     */
    fun digestOf(script: Path): String = Sha256.ofFile(script)

    private fun JsonObject.digest(field: String): String? =
        text(field)?.takeIf { DIGEST.matches(it) }

    private const val FIELD_SCHEMA: String = "schema"
    private const val FIELD_SCRIPT: String = "scriptSha256"
    private const val FIELD_CONTRACT: String = "contract"
    private const val FIELD_CONTRACT_DIGEST: String = "contractSha256"
    private const val FIELD_ENGINE_VERSION: String = "engineVersion"
    const val FIELD_FORM: String = "form"
    private val FIELDS: Set<String> =
        setOf(FIELD_SCHEMA, FIELD_SCRIPT, FIELD_CONTRACT, FIELD_CONTRACT_DIGEST, FIELD_ENGINE_VERSION)
    private val FIELDS_FORM: Set<String> = FIELDS + FIELD_FORM
    private val DIGEST: Regex = Regex("[0-9a-f]{64}")
    private val PRETTY: Json = Json { prettyPrint = true }
}

/**
 * The judgment of the guided presentation a manifest carries beside its contract.
 */
internal object FormPresentationJudgment {

    /**
     * Why the presentation [form] cannot place the contract's parameters, or null when it can.
     *
     * The design is judged against exactly what a reader of the presentation judges: the one
     * UI schema version this build reads, closed keys at the form, page, group and field
     * levels, every list present, page and group identities claimed once, every placed field
     * declared by the contract, claimed once and asking for a widget this build draws that its
     * declared parameter type can honour via [FormDescription.honoursWidget], and every
     * condition readable with its ordering literals base-ten integers. Each refusal names the
     * field, key or schema at fault.
     *
     * This judges presentation compatibility for describing a manifest only; it does not
     * approve the script or validate runtime parameter values.
     */
    fun refusalOf(form: JsonObject, contract: List<ParameterSpec>): String? {
        val declared = contract.associateBy { it.name }
        unknownKeyOf(form.keys, FORM_KEYS, ParameterManifest.FIELD_FORM)?.let { return it }
        val schema = form.text("schema") ?: return "the presentation form's 'schema' is not a text"
        if (schema != FORM_UI_SCHEMA) {
            return "the presentation form is of the schema '$schema', and this build reads '$FORM_UI_SCHEMA'"
        }
        val claimed = HashSet<String>()
        val groupIds = HashSet<String>()
        val pages = requiredListOf(form, "pages", ParameterManifest.FIELD_FORM)
        val pageList = pages.first ?: return pages.second
        val pageIds = HashSet<String>()
        for ((index, entry) in pageList.withIndex()) {
            val where = "${ParameterManifest.FIELD_FORM}.pages[$index]"
            val page = entry as? JsonObject ?: return "the presentation page at $where is not an object"
            unknownKeyOf(page.keys, FORM_PAGE_KEYS, where)?.let { return it }
            val id = page.text("id")?.takeIf { it.isNotBlank() }
                ?: return "the presentation page at $where names no id"
            if (!pageIds.add(id)) return "two pages of the presentation carry the id '$id'"
            titleRefusalOf(page, where)?.let { return it }
            val pageGroups = requiredListOf(page, "groups", where)
            val pageGroupList = pageGroups.first ?: return pageGroups.second
            groupsRefusalOf(pageGroupList, "$where.groups", declared, claimed, groupIds)?.let { return it }
            val pageFields = requiredListOf(page, "fields", where)
            val pageFieldList = pageFields.first ?: return pageFields.second
            fieldsRefusalOf(pageFieldList, "$where.fields", declared, claimed)?.let { return it }
        }
        val topGroups = requiredListOf(form, "groups", ParameterManifest.FIELD_FORM)
        val topGroupList = topGroups.first ?: return topGroups.second
        groupsRefusalOf(topGroupList, "${ParameterManifest.FIELD_FORM}.groups", declared, claimed, groupIds)?.let { return it }
        val topFields = requiredListOf(form, "fields", ParameterManifest.FIELD_FORM)
        val topFieldList = topFields.first ?: return topFields.second
        return fieldsRefusalOf(topFieldList, "${ParameterManifest.FIELD_FORM}.fields", declared, claimed)
    }

    private fun fieldsRefusalOf(
        list: JsonArray,
        where: String,
        declared: Map<String, ParameterSpec>,
        claimed: MutableSet<String>,
    ): String? {
        for ((index, entry) in list.withIndex()) {
            val at = "$where[$index]"
            val field = entry as? JsonObject ?: return "the presentation field at $at is not an object"
            unknownKeyOf(field.keys, FORM_FIELD_KEYS, at)?.let { return it }
            val name = field.text("name")?.takeIf { it.isNotBlank() }
                ?: return "the field at $at names no parameter"
            val spec = declared[name]
                ?: return "the presentation places the parameter '$name' at $at, which the contract does not declare"
            if (!claimed.add(name)) return "the presentation claims the parameter '$name' twice, at $at"
            val widgetName = field.text("widget") ?: return "the field '$name' at $at asks for no widget"
            val widget = FORM_WIDGETS[widgetName]
                ?: return "the field '$name' asks for the widget '$widgetName', which this build does not draw"
            if (!FormDescription.honoursWidget(spec.type, widget)) {
                return "the field '$name' asks for the widget '$widgetName', and a parameter of the type " +
                    "'${spec.type}' cannot be edited with it"
            }
            if (field.containsKey("label") && field.text("label") == null) {
                return "the field '$name' at $at.label is not a text"
            }
            if (field.containsKey("required") && (field["required"] as? JsonPrimitive)?.booleanOrNull == null) {
                return "the field '$name' at $at.required is not a flag"
            }
            for (key in listOf("requiredWhen", "visibleWhen")) {
                if (field.containsKey(key)) conditionRefusalOf(field[key], "$at.$key", name)?.let { return it }
            }
        }
        return null
    }

    private fun groupsRefusalOf(
        list: JsonArray,
        where: String,
        declared: Map<String, ParameterSpec>,
        claimed: MutableSet<String>,
        groupIds: MutableSet<String>,
    ): String? {
        for ((index, entry) in list.withIndex()) {
            val at = "$where[$index]"
            val group = entry as? JsonObject ?: return "the presentation group at $at is not an object"
            unknownKeyOf(group.keys, FORM_GROUP_KEYS, at)?.let { return it }
            val id = group.text("id")?.takeIf { it.isNotBlank() }
                ?: return "the presentation group at $at names no id"
            if (!groupIds.add(id)) return "two groups of the presentation carry the id '$id'"
            titleRefusalOf(group, at)?.let { return it }
            val groupFields = requiredListOf(group, "fields", at)
            val groupFieldList = groupFields.first ?: return groupFields.second
            fieldsRefusalOf(groupFieldList, "$at.fields", declared, claimed)?.let { return it }
        }
        return null
    }

    private fun conditionRefusalOf(element: JsonElement?, where: String, fieldName: String): String? {
        val condition = try {
            element?.let { Json.decodeFromJsonElement(serializer<ParameterCondition>(), it) }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return "the field '$fieldName' at $where carries a condition this build does not read"
        return orderingRefusalOf(condition, where, fieldName)
    }

    private fun orderingRefusalOf(condition: ParameterCondition, where: String, fieldName: String): String? =
        when (condition) {
            is ParameterCondition.Comparison -> {
                if (condition.operator !in FORM_ORDERING_OPERATORS) {
                    null
                } else {
                    listOf(condition.left, condition.right)
                        .filterIsInstance<ParameterOperand.Literal>()
                        .firstOrNull { it.value.toLongOrNull() == null }
                        ?.let { "the field '$fieldName' at $where orders the literal '${it.value}', which is not a base-ten integer" }
                }
            }
            is ParameterCondition.Not -> orderingRefusalOf(condition.condition, where, fieldName)
            is ParameterCondition.All ->
                condition.conditions.firstNotNullOfOrNull { orderingRefusalOf(it, where, fieldName) }
            is ParameterCondition.Any ->
                condition.conditions.firstNotNullOfOrNull { orderingRefusalOf(it, where, fieldName) }
        }

    private fun unknownKeyOf(keys: Set<String>, allowed: Set<String>, where: String): String? =
        keys.firstOrNull { it !in allowed }?.let { "the presentation at $where carries the unknown key '$it'" }

    private fun requiredListOf(
        container: JsonObject,
        key: String,
        where: String,
    ): Pair<JsonArray?, String?> {
        val element = container[key] ?: return null to "the presentation at $where carries no '$key' list"
        val list = element as? JsonArray ?: return null to "the $where.$key list is not a list"
        return list to null
    }

    private fun titleRefusalOf(container: JsonObject, where: String): String? {
        if (!container.containsKey("title") || container.text("title") != null) return null
        return "the presentation at $where.title is not a text"
    }

    /** The one presentation schema version this build reads. */
    private const val FORM_UI_SCHEMA: String = "pipelinek.form-ui/1"

    private val FORM_KEYS: Set<String> = setOf("schema", "pages", "groups", "fields")
    private val FORM_PAGE_KEYS: Set<String> = setOf("id", "title", "groups", "fields")
    private val FORM_GROUP_KEYS: Set<String> = setOf("id", "title", "fields")
    private val FORM_FIELD_KEYS: Set<String> =
        setOf("name", "label", "widget", "required", "requiredWhen", "visibleWhen")
    private val FORM_WIDGETS: Map<String, FormWidget> = FormWidget.entries.associateBy { it.name.lowercase() }
    private val FORM_ORDERING_OPERATORS: Set<ParameterOperator> = setOf(
        ParameterOperator.LESS_THAN,
        ParameterOperator.LESS_OR_EQUAL,
        ParameterOperator.GREATER_THAN,
        ParameterOperator.GREATER_OR_EQUAL,
    )
}

/**
 * A manifest as it was read: the digest of its script, its declaration, the digest it names
 * that declaration with, the version of the engine that wrote it, and the guided presentation
 * it carries beside the declaration, or null when it carries none. The presentation is never
 * part of the digest.
 */
internal data class ApprovedParameterManifest(
    val scriptSha256: String,
    val contract: List<ParameterSpec>,
    val contractSha256: String,
    val engineVersion: String,
    val form: JsonObject? = null,
)

/** What the reading of a manifest found. */
internal sealed interface ParameterManifestReading {

    /** The text is a manifest of this build's shape. */
    data class Read(val manifest: ApprovedParameterManifest) : ParameterManifestReading

    /** The text is not, and [detail] says what it is instead. */
    data class Unreadable(val detail: String) : ParameterManifestReading
}
