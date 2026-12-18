package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The value a declared parameter takes when a caller delivers nothing.
 *
 * The states are distinct declarations and not spellings of a nullable text: [Absent] says the
 * parameter declares no default, [Text] says it declares a text — the empty text included — and
 * [Flag] says it declares a boolean, so a boolean default is never carried as the text of a
 * boolean.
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
     * The canonical text of the declared default, or null when the parameter declares none.
     *
     * A [Flag] answers the text of the boolean it is and a [Text] answers its own value, which
     * may be the empty text. The three states therefore never collapse into one another.
     */
    fun textOrNull(): String? = when (this) {
        Absent -> null
        is Text -> value
        is Flag -> value.toString()
    }
}
