package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FormDescriptor
import dev.rubentxu.pipeline.v2.domain.FormField
import dev.rubentxu.pipeline.v2.domain.FormGroup
import dev.rubentxu.pipeline.v2.domain.FormPage
import dev.rubentxu.pipeline.v2.domain.FormWidget

/**
 * The marker of the form layer: the scopes a `form { }` block opens.
 *
 * It separates the form from itself, so the scope of a page cannot reach the calls of the
 * scope of the form, and the scope of a group cannot reach the calls of the scope of a page.
 */
@DslMarker
annotation class FormDslMarker

/**
 * Receiver scope for the `form { }` block inside `pipeline { }`.
 *
 * ## What the block declares
 *
 * The PRESENTATION of the parameters the pipeline declares: the pages they sit in, the groups
 * they belong to, the label each one carries and the widget that edits it. The block is
 * optional, and a pipeline that declares none is described by its parameters alone.
 *
 * ## What the block does NOT declare
 *
 * A parameter, an obligation, a constraint or a condition. A field names a parameter the
 * `parameters { }` block declares; it never declares one. The obligation of a parameter is
 * the declaration's, and a form that stated one would be a second judge about what a run
 * accepts.
 *
 * ## What is refused where it is declared
 *
 * A field that names a parameter nobody declares, a field whose widget the declared type
 * cannot honour, a page or a group whose id another one already carries, and a parameter that
 * two fields claim. Each of them is refused with the offending declaration named, because a
 * form that cannot be honoured is not a form: it is a promise no consumer could keep.
 */
@FormDslMarker
class FormScope {
    private val pages = mutableListOf<FormPage>()
    private val groups = mutableListOf<FormGroup>()
    private val fields = mutableListOf<FormField>()

    /**
     * One page of the form: a set of groups and fields a consumer may show on its own.
     *
     * A page is not a wizard step: nothing obliges a consumer to show one page at a time, and
     * a consumer that shows every page at once is showing the same descriptor.
     *
     * @param id the name of the page among the pages of this form
     * @param title the text a consumer shows for the page, or `null` for none
     */
    fun page(id: String, title: String? = null, block: FormPageScope.() -> Unit) {
        val scope = FormPageScope()
        scope.block()
        pages += scope.build(id, title)
    }

    /**
     * One group of the form, outside any page: a set of fields a consumer shows together.
     *
     * @param id the name of the group among the groups of this form
     * @param title the text a consumer shows for the group, or `null` for none
     */
    fun group(id: String, title: String? = null, block: FormGroupScope.() -> Unit) {
        val scope = FormGroupScope()
        scope.block()
        groups += scope.build(id, title)
    }

    /**
     * One field of the form, outside any group and any page.
     *
     * @param name the name of a parameter the pipeline declares
     * @param label the short text a consumer shows for the field, or `null` for none
     * @param widget the widget the field is edited with, or `null` for the one its type implies
     */
    fun field(name: String, label: String? = null, widget: FormWidget? = null) {
        fields += FormField(name = name, label = label, widget = widget)
    }

    /**
     * The descriptor this scope declares, before it is judged against the declaration of the
     * parameters.
     *
     * The judgement needs the declaration, and the declaration belongs to another scope, so it
     * happens where both are known.
     */
    internal fun build(): FormDescriptor =
        FormDescriptor(pages = pages.toList(), groups = groups.toList(), fields = fields.toList())
}

/**
 * Receiver scope for the body of a `page { }`.
 *
 * The page holds groups and fields; it does not hold pages, because a page inside a page is
 * a navigation this product does not describe.
 */
@FormDslMarker
class FormPageScope {
    private val groups = mutableListOf<FormGroup>()
    private val fields = mutableListOf<FormField>()

    /**
     * One group of the page.
     *
     * @param id the name of the group among the groups of this form
     * @param title the text a consumer shows for the group, or `null` for none
     */
    fun group(id: String, title: String? = null, block: FormGroupScope.() -> Unit) {
        val scope = FormGroupScope()
        scope.block()
        groups += scope.build(id, title)
    }

    /**
     * One field of the page.
     *
     * @param name the name of a parameter the pipeline declares
     * @param label the short text a consumer shows for the field, or `null` for none
     * @param widget the widget the field is edited with, or `null` for the one its type implies
     */
    fun field(name: String, label: String? = null, widget: FormWidget? = null) {
        fields += FormField(name = name, label = label, widget = widget)
    }

    internal fun build(id: String, title: String?): FormPage =
        FormPage(id = id, title = title, groups = groups.toList(), fields = fields.toList())
}

/**
 * Receiver scope for the body of a `group { }`.
 */
@FormDslMarker
class FormGroupScope {
    private val fields = mutableListOf<FormField>()

    /**
     * One field of the group.
     *
     * @param name the name of a parameter the pipeline declares
     * @param label the short text a consumer shows for the field, or `null` for none
     * @param widget the widget the field is edited with, or `null` for the one its type implies
     */
    fun field(name: String, label: String? = null, widget: FormWidget? = null) {
        fields += FormField(name = name, label = label, widget = widget)
    }

    internal fun build(id: String, title: String?): FormGroup =
        FormGroup(id = id, title = title, fields = fields.toList())
}
