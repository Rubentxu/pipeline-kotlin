package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The value a declared parameter takes when a caller delivers nothing.
 *
 * The states are distinct declarations and not spellings of a nullable text: [Absent] says the
 * parameter declares no default, [Text] says it declares a text — the empty text included — and
 * [Flag] says it declares a boolean, so a boolean default is never carried as the text of a
 * boolean. [Conditional] says the default is CHOSEN by a condition over other declared
 * parameters, and carries the two defaults the choice is between.
 *
 * The domain carries the declaration and does not interpret the name in [ParameterSpec.type]:
 * whoever validates a declaration refuses a [Flag] on a parameter that is not boolean, and a
 * [Text] on one that is.
 */
@Serializable
sealed interface ParameterDefault {

    /** The parameter declares no default. */
    @Serializable
    @SerialName("absent")
    data object Absent : ParameterDefault

    /** The parameter declares a text, possibly the empty text. */
    @Serializable
    @SerialName("text")
    data class Text(val value: String) : ParameterDefault

    /** The parameter declares a boolean. */
    @Serializable
    @SerialName("flag")
    data class Flag(val value: Boolean) : ParameterDefault

    /**
     * The parameter declares a default CHOSEN by [condition].
     *
     * The condition reads other declared parameters, and the default is [whenTrue] when it
     * holds and [whenFalse] when it does not. A branch may itself be [Absent], so a condition
     * can leave the parameter without a default.
     *
     * The two branches are defaults and not texts, so a boolean parameter chooses between two
     * booleans and a choice parameter chooses between two texts of its set.
     */
    @Serializable
    @SerialName("conditional")
    data class Conditional(
        val condition: ParameterCondition,
        val whenTrue: ParameterDefault,
        val whenFalse: ParameterDefault,
    ) : ParameterDefault

    /**
     * The canonical text of the declared default, or null when the parameter declares none.
     *
     * A [Flag] answers the text of the boolean it is and a [Text] answers its own value, which
     * may be the empty text. The three states therefore never collapse into one another.
     *
     * A [Conditional] answers null: it declares no single default, and the text of the
     * condition that chooses one is [canonicalText] of the whole default.
     */
    fun textOrNull(): String? = when (this) {
        Absent -> null
        is Text -> value
        is Flag -> value.toString()
        is Conditional -> null
    }

    /**
     * The canonical text of this default, used to name a declaration by digest.
     *
     * The text of a default that declares no default is the dash, and the text of one that
     * declares a value is the length of the value and the value, so an absent default and an
     * empty one are two texts. A [Conditional] carries the text of its condition and of its
     * two branches.
     */
    fun canonicalText(): String = when (this) {
        Absent -> "-"
        is Text -> value.length.toString() + ":" + value
        is Flag -> value.toString().length.toString() + ":" + value.toString()
        is Conditional -> "cond(" + condition.canonicalText() +
            whenTrue.canonicalText() + whenFalse.canonicalText() + ")"
    }
}
