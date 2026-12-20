package dev.rubentxu.pipeline.v2.dsl

/**
 * The value of a parameter a pipeline declared, read while its plan is built.
 *
 * ## Why the value is TYPED
 *
 * Because the declaration says which shape a parameter has, and the shape is what a script
 * branches on. A boolean answered as the text `"true"` would be a value every script parses
 * its own way; the cases are therefore the three types the product knows — [Text], [Flag] and
 * [Choice] — plus [Absent], which is a state of its own, and [Inactive], which is another.
 *
 * ## Why ABSENT is a case and not the empty text
 *
 * Because a parameter that declares no default and was not delivered was never provisioned,
 * and one that carries `""` was provisioned with the empty text. An optional parameter that is
 * absent is [Absent]; the empty text is `Text("")`. A script that needs to tell the two apart
 * can, and one that does not still has a case for each.
 *
 * ## Why INACTIVE is a case and not ABSENT
 *
 * Because a parameter whose condition does not hold is not part of THIS run: it is not a
 * parameter nobody provisioned, it is a parameter the run does not have. It carries no value,
 * it is not exported to the environment of the steps, and its obligation is suspended. A
 * script that asks for it is answered [Inactive] and can tell the two states apart.
 *
 * ## What it is NOT
 *
 * It is not the refusal of a required parameter that was not delivered: that refusal is
 * decided when the run starts, against the same declaration, by [RunInputs]. Reading a
 * required parameter that no one delivered answers [Absent], and the run is refused before any
 * step of it executes.
 */
sealed interface ParameterValue {

    /**
     * A boolean parameter with a value.
     *
     * The declaration's type is `boolean` and the value was `true` or `false`, spelled
     * exactly; the text is not carried beside the flag, so nothing can disagree with the
     * answer.
     */
    data class Flag(val value: Boolean) : ParameterValue

    /**
     * A text parameter with a value.
     *
     * The declaration's type is `string`. The empty text is `Text("")` and is a VALUE: it is
     * not [Absent].
     */
    data class Text(val value: String) : ParameterValue

    /**
     * A choice parameter with one of the texts its declaration accepts.
     *
     * The declaration's type is `choice` and the value is one of the texts the declaration
     * names; a text outside the set never reaches a script. The type `dynamic` answers this
     * case too: its set is the one the provider offers, and the run is refused before a
     * value outside that set reaches a script.
     */
    data class Choice(val value: String) : ParameterValue

    /**
     * The parameter was not delivered and its declaration carries no default.
     *
     * This is the state of a parameter nobody delivered whose declaration declares no default,
     * whether the declaration calls it optional or required. It is neither an empty text nor a
     * refusal: a required parameter in this state is refused when the run starts, before any
     * step of it executes, and the read still answers this case and not an invented value.
     */
    data object Absent : ParameterValue

    /**
     * The parameter is not part of this run, because its condition does not hold.
     *
     * An inactive parameter carries no value and is not exported to the environment of the
     * steps, and its obligation is suspended. It is NOT [Absent]: a parameter nobody
     * provisioned is a parameter of the signature that carries nothing, while an inactive
     * parameter is not part of the signature at all.
     */
    data object Inactive : ParameterValue
}
