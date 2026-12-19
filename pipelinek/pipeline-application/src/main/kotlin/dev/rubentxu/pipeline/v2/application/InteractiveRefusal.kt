package dev.rubentxu.pipeline.v2.application

/**
 * Why the interactive session of a run will not answer it.
 *
 * ## Why these are WORDS
 *
 * Because the refusal travels: a consumer that branches on the reason of a refusal has to
 * tell "this invocation cannot ask" from "this value does not fit", and the word is what it
 * branches on. The refusals of the session itself are the few the engine has no word for;
 * everything else is refused with the word of the judge that decided it.
 */
internal sealed interface InteractiveRefusal {

    /** The word that names the rule that was broken. */
    val reason: String

    /** The sentence that says which rule it was. */
    val detail: String

    /**
     * The invocation has no terminal to ask on.
     *
     * It is a refusal and not a question because asking a question nobody can answer is the
     * way a pipeline hangs: a run that waits for a terminal that is not there waits for
     * ever. The values are better delivered than asked for, and the refusal says where.
     */
    data object NoTerminal : InteractiveRefusal {
        override val reason: String = "the-interactive-session-has-no-terminal"

        override val detail: String =
            "the invocation has no terminal to ask on, and a run whose parameters nobody " +
                "delivered is never asked for in a pipeline that has nobody to answer; " +
                "deliver them with '--run-inputs' instead"
    }
}
