package dev.rubentxu.pipeline.v2.application

import java.io.Console

/**
 * Where the answers of an interactive session come from.
 *
 * ## What a source may NOT do
 *
 * Invent a value. A source answers with what the operator typed or with nothing at all, and
 * the JUDGE decides whether the answer fits the declaration. A source that corrected a value
 * would be a second judge.
 */
internal fun interface ParameterAnswerSource {

    /**
     * The answer for [prompt], or null when this source has none.
     */
    fun answer(prompt: ParameterPrompt): String?
}

/**
 * The terminal an interactive session asks on.
 *
 * ## Why there is a seam here
 *
 * Because a session that asks a question has to be able to say that it CANNOT ask one, and
 * because the instrument that measures the session must not have to own a terminal. The
 * terminal is therefore a value the session is given, and the terminal of the process is
 * the default one.
 */
internal interface ParameterTerminal {

    /** Whether there is a terminal to ask on. */
    val available: Boolean

    /** Shows [line] to the operator. */
    fun show(line: String)

    /** The line the operator typed, or null when there is none. */
    fun read(): String?
}

/**
 * The terminal of the process.
 *
 * ## What counts as a terminal
 *
 * The console of the process, and the console is there only when the process has one: a
 * process whose input was redirected has no terminal to ask on, and asking anyway is how a
 * pipeline waits for an answer that is never coming.
 *
 * ## Why the prompt goes to the CONSOLE and not to the standard output
 *
 * Because the standard output of a run may carry the machine's answer — a JSON document, a
 * receipt — and a question in the middle of it would break the consumer that reads it. The
 * console is the operator's lane.
 */
internal object SystemParameterTerminal : ParameterTerminal {

    private val console: Console? = System.console()

    override val available: Boolean get() = console != null

    override fun show(line: String) {
        val target = console ?: return
        target.printf("%s%n", line)
        target.flush()
    }

    override fun read(): String? = console?.readLine()
}

/**
 * The source that asks the operator on the terminal.
 *
 * ## What it does when there is no terminal
 *
 * It refuses, and it refuses BEFORE it shows anything: an invocation that cannot ask must
 * not show a question it cannot answer. The refusal is the session's own, with a word of its
 * own, because the judge has no word for a question nobody was asked.
 */
internal class TerminalParameterAnswers(
    private val terminal: ParameterTerminal = SystemParameterTerminal,
) : ParameterAnswerSource {

    override fun answer(prompt: ParameterPrompt): String? {
        if (!terminal.available) {
            ParameterRefusal.againstInteractive(InteractiveRefusal.NoTerminal)
        }
        terminal.show(prompt.line())
        return terminal.read()
    }
}
