package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FormDescriptor
import dev.rubentxu.pipeline.v2.domain.FormField
import dev.rubentxu.pipeline.v2.domain.FormGroup
import dev.rubentxu.pipeline.v2.domain.FormWidget
import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The judgment over a declared form: whether it can be honoured against the declaration of the
 * parameters it shows.
 *
 * ## Why it is a JUDGMENT and not a projection
 *
 * Because a form is only useful when every field it declares can be shown and every value it
 * collects can be delivered. A field that names a parameter nobody declares collects a value
 * no run accepts; a field whose widget the type cannot honour asks the consumer for a
 * capability the engine does not have; a parameter that two fields claim is two answers about
 * where its value comes from. Each of them is refused, with the offending declaration named,
 * because a form that cannot be honoured is not a form.
 *
 * ## Why it is ONE judgment
 *
 * Because the declaration is read here and nowhere else: the types and the names come from the
 * same [ParameterSpec] the validator reads, so the form and the run cannot disagree about what
 * a parameter is.
 */
internal object FormRules {

    /**
     * The refusal the declared form earns, or null when it can be honoured.
     */
    fun refusal(declaration: List<ParameterSpec>, form: FormDescriptor): FormRefusal? {
        val declared = declaration.associateBy { it.name }
        val claimed = HashSet<String>()
        val pageIds = HashSet<String>()
        val groupIds = HashSet<String>()
        for (page in form.pages) {
            if (!pageIds.add(page.id)) {
                return FormRefusal.DuplicatePage(page.id)
            }
            val pageRefusal = refusalOfFields(page.fields, declared, claimed)
            if (pageRefusal != null) return pageRefusal
            for (group in page.groups) {
                val groupRefusal = refusalOfGroup(group, declared, claimed, groupIds)
                if (groupRefusal != null) return groupRefusal
            }
        }
        for (group in form.groups) {
            val groupRefusal = refusalOfGroup(group, declared, claimed, groupIds)
            if (groupRefusal != null) return groupRefusal
        }
        return refusalOfFields(form.fields, declared, claimed)
    }

    /**
     * The widget a consumer edits a value of [type] with, or null when the type names one this
     * product does not know.
     *
     * The widget is implied by the type, so a form that declares none does not have to say it:
     * a boolean is edited with a switch, a closed set with a list of its texts, and a text with
     * one line.
     */
    fun impliedWidget(type: String): FormWidget? = when (type) {
        RunInputs.TYPE_BOOLEAN -> FormWidget.TOGGLE
        RunInputs.TYPE_CHOICE -> FormWidget.SELECT
        RunInputs.TYPE_DYNAMIC -> FormWidget.SELECT
        RunInputs.TYPE_STRING -> FormWidget.TEXT
        else -> null
    }

    /**
     * Whether a field edited with [widget] can hold a value of [type].
     *
     * The rule is the type's: a boolean is two texts, a closed set is one of its texts, and a
     * text is any text. A widget outside that is a capability the engine does not have, and a
     * field that asks for it is refused where it is declared.
     */
    private fun honours(type: String, widget: FormWidget): Boolean = when (type) {
        RunInputs.TYPE_BOOLEAN -> widget == FormWidget.TOGGLE
        RunInputs.TYPE_CHOICE -> widget == FormWidget.SELECT
        RunInputs.TYPE_DYNAMIC -> widget == FormWidget.SELECT
        RunInputs.TYPE_STRING -> widget == FormWidget.TEXT || widget == FormWidget.TEXTAREA
        else -> false
    }

    private fun refusalOfGroup(
        group: FormGroup,
        declared: Map<String, ParameterSpec>,
        claimed: MutableSet<String>,
        groupIds: MutableSet<String>,
    ): FormRefusal? {
        if (!groupIds.add(group.id)) {
            return FormRefusal.DuplicateGroup(group.id)
        }
        return refusalOfFields(group.fields, declared, claimed)
    }

    private fun refusalOfFields(
        fields: List<FormField>,
        declared: Map<String, ParameterSpec>,
        claimed: MutableSet<String>,
    ): FormRefusal? {
        for (field in fields) {
            val spec = declared[field.name]
                ?: return FormRefusal.UnknownParameter(field.name, field.name)
            if (!claimed.add(field.name)) {
                return FormRefusal.DuplicatedField(field.name)
            }
            val widget = field.widget
            if (widget != null && !honours(spec.type, widget)) {
                return FormRefusal.UnsupportedWidget(field.name, widget, spec.type)
            }
        }
        return null
    }
}

/**
 * Why a declared form cannot be honoured.
 *
 * Every case names the declaration that is wrong, so the author reads which field, which page
 * or which group has to change.
 */
internal sealed interface FormRefusal {

    /** The reason a reader of a refusal is given. */
    val reason: String

    /** The detail that names the offending declaration. */
    val detail: String

    /** A field names a parameter the declaration does not carry. */
    data class UnknownParameter(val field: String, val parameter: String) : FormRefusal {
        override val reason: String = "the-form-names-a-parameter-nobody-declares"
        override val detail: String =
            "the field '$field' names the parameter '$parameter', and the pipeline declares no " +
                "parameter with that name"
    }

    /** Two fields of the same form claim the same parameter. */
    data class DuplicatedField(val field: String) : FormRefusal {
        override val reason: String = "the-form-claims-a-parameter-twice"
        override val detail: String =
            "two fields of the same form claim the parameter '$field', and a parameter has one " +
                "value"
    }

    /** A field asks for a widget the declared type cannot honour. */
    data class UnsupportedWidget(
        val field: String,
        val widget: FormWidget,
        val type: String,
    ) : FormRefusal {
        override val reason: String = "the-form-asks-for-a-widget-the-type-cannot-honour"
        override val detail: String =
            "the field '$field' asks for the widget '$widget', and a parameter of the type " +
                "'$type' cannot be edited with it"
    }

    /** Two pages of the same form carry the same id. */
    data class DuplicatePage(val page: String) : FormRefusal {
        override val reason: String = "the-form-repeats-a-page-id"
        override val detail: String = "two pages of the same form carry the id '$page'"
    }

    /** Two groups of the same form carry the same id. */
    data class DuplicateGroup(val group: String) : FormRefusal {
        override val reason: String = "the-form-repeats-a-group-id"
        override val detail: String = "two groups of the same form carry the id '$group'"
    }
}
