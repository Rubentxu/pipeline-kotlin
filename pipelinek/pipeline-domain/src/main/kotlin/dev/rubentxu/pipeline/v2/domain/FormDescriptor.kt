package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.Serializable

/**
 * The presentation a pipeline declares for the parameters it accepts.
 *
 * ## What this is
 *
 * A description of how the parameters are SHOWN: the pages and the groups they sit in, the
 * label each one carries and the widget that edits it. It says nothing about which values are
 * accepted: that is the declaration, and the declaration has one owner.
 *
 * ## What it does NOT carry
 *
 * An obligation, a constraint or a condition. A form that stated an obligation would be a
 * second judge about what a run accepts, and the two judges could disagree. The visibility of
 * a field is the ACTIVITY CONDITION of its parameter, read from the declaration; the widget is
 * a hint about how to edit a value, never about which values are legal.
 *
 * ## Every level is OPTIONAL
 *
 * A pipeline that declares no form carries no descriptor at all, and a descriptor with no
 * pages, no groups and no fields presents NO field: an empty form is a form that shows
 * nothing, and it is not an error. A form may also present a SUBSET of the declared
 * parameters: the fields it declares are the ones it presents, and a parameter it does not
 * mention keeps being governed by the descriptor of the values, never by the form. Neither of
 * them is a wizard: a page is a group of fields a consumer MAY show one at a time, and a
 * consumer that shows them all at once is showing the same descriptor.
 */
@Serializable
data class FormDescriptor(
    /** The pages the fields are spread over, in declaration order. */
    val pages: List<FormPage> = emptyList(),
    /** The groups that belong to no page, in declaration order. */
    val groups: List<FormGroup> = emptyList(),
    /** The fields that belong to no group and to no page, in declaration order. */
    val fields: List<FormField> = emptyList(),
)

/**
 * One page of a form: a group of groups and fields a consumer may show on its own.
 *
 * The [id] names the page among the pages of the same descriptor, so it may not be blank and
 * no two pages of one descriptor may share it: two pages with the same name are two answers
 * about which page a field belongs to.
 */
@Serializable
data class FormPage(
    val id: String,
    /** The title a consumer shows for the page, or `null` when the page declares none. */
    val title: String? = null,
    /** The groups the page holds, in declaration order. */
    val groups: List<FormGroup> = emptyList(),
    /** The fields the page holds outside any group, in declaration order. */
    val fields: List<FormField> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "FormPage.id must not be blank" }
    }
}

/**
 * One group of a form: a set of fields a consumer shows together.
 *
 * The [id] names the group among the groups of the same descriptor, so it may not be blank and
 * no two groups of one descriptor may share it: a group id is the key a consumer resolves a
 * field's group by, and two groups under one key are two answers.
 */
@Serializable
data class FormGroup(
    val id: String,
    /** The title a consumer shows for the group, or `null` when the group declares none. */
    val title: String? = null,
    /** The fields the group holds, in declaration order. */
    val fields: List<FormField> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "FormGroup.id must not be blank" }
    }
}

/**
 * One field of a form: the presentation of ONE declared parameter.
 *
 * The [name] is the name of a declared parameter, and the form does not declare a parameter:
 * a field whose name no declaration carries has no value to edit.
 *
 * The [label] is the short text a consumer shows for the field. The explanation of the
 * parameter is its description, which the declaration carries; the label and the description
 * are two different texts for two different jobs.
 *
 * The [widget] is a HINT about how to edit the value, and it may be absent: an absent widget
 * is the widget the declared type implies. A widget the declared type cannot honour is refused
 * where it is declared, because a form that promised a widget the engine does not support
 * would be a form whose every submission is refused.
 */
@Serializable
data class FormField(
    val name: String,
    /** The short text a consumer shows for the field, or `null` when the field declares none. */
    val label: String? = null,
    /** The widget the field is edited with, or `null` for the widget the type implies. */
    val widget: FormWidget? = null,
) {
    init {
        require(name.isNotBlank()) { "FormField.name must not be blank" }
    }
}

/**
 * The widget a field is edited with.
 *
 * The set is CLOSED because a widget a consumer does not know is a widget it cannot render, and
 * a field whose widget nobody can render is a field the consumer would have to invent. Each
 * case names a way of editing a TEXT, which is what every value of a parameter is.
 */
@Serializable
enum class FormWidget {
    /** One line of text. */
    TEXT,

    /** Several lines of text. */
    TEXTAREA,

    /** Two states, offered as a switch. */
    TOGGLE,

    /** One of a closed set of texts, offered as a list of choices. */
    SELECT,
}
