package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterDefault

/**
 * The owner of the value by default a parameter declaration carries.
 *
 * Every spelling of a parameter — the current one and the historical one — ends here, so
 * the question "which value, if any, did the author write?" is answered in exactly one
 * place. The caller performs the effect: [ParametersScope] adds the resulting declaration
 * to the plan.
 *
 * ## Why absent, empty and false stay apart
 *
 * `null` means the author wrote no default, and the parameter stays
 * [ParameterDefault.Absent]: an omitted parameter remains absent instead of taking an
 * invented value. An empty text is a written default — [ParameterDefault.Text] holding
 * `""` — because the author asked for exactly that text. `false` is a written default of
 * the boolean it is — [ParameterDefault.Flag] holding `false` — and never collapses into
 * absent. Only `null` is absence; every written value, however empty or false, is a value.
 *
 * ## Why the current spelling wins
 *
 * When both spellings arrive, the current one (`defaultValue`) is the one the author
 * writes today, so it takes precedence whenever it was written. A `null` current value
 * means the author did not write it, and the historical spelling (`default`) supplies the
 * value then — including `""` and `false`, which are written values and therefore win
 * over any historical one.
 */
internal object ParameterDefaults {

    /**
     * The value by default of a text parameter: [ParameterDefault.Absent] when the author
     * wrote no default, and the text it wrote — the empty text included — when it did.
     */
    fun text(value: String?): ParameterDefault =
        if (value == null) {
            ParameterDefault.Absent
        } else {
            ParameterDefault.Text(value)
        }

    /**
     * The value by default of a text parameter declared with either spelling.
     *
     * The current spelling wins when written; the historical one supplies the value when
     * the current one was not written.
     */
    fun text(current: String?, legacy: String?): ParameterDefault = text(current ?: legacy)

    /**
     * The value by default of a boolean parameter: [ParameterDefault.Absent] when the
     * author wrote no default, and the boolean it wrote when it did — `false` included.
     */
    fun flag(value: Boolean?): ParameterDefault =
        if (value == null) {
            ParameterDefault.Absent
        } else {
            ParameterDefault.Flag(value)
        }

    /**
     * The value by default of a boolean parameter declared with either spelling.
     *
     * The current spelling wins when written; the historical one supplies the value when
     * the current one was not written.
     */
    fun flag(current: Boolean?, legacy: Boolean?): ParameterDefault = flag(current ?: legacy)
}
