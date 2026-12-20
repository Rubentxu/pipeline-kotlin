package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome

/**
 * The refusals of an invocation, said ONCE, in the words the operator reads.
 *
 * ## What this is
 *
 * The ONE place where a refusal of an invocation becomes a sentence: what the refusal is
 * ABOUT, the WORD of the rule that broke, and the sentence that says which rule it was.
 *
 * SEVEN routes refuse here, and they refuse for different reasons: the check of the
 * delivered values against the DECLARATION of the pipeline, the export of the effective
 * values to the ENVIRONMENT of the steps, the resolution of the OPTIONS of a parameter, the
 * arrival of the values from two places at once, the reading of the SNAPSHOT that carries
 * the values, the answer of the INTERACTIVE session that could not answer for them, and the
 * DESCRIPTION of the parameters of the script. All of them go through here, so they cannot
 * answer the same question with two different sentences.
 *
 * ## Which of them NAME a parameter
 *
 * Three of the seven name the parameter the refusal is about: the declaration —when the
 * refusal it carries names one— the export and the options. The other four —the two places,
 * the snapshot, the interactive session and the description of the script— name none: their
 * subject is the run or the snapshot that carries it, and never the name of a parameter they
 * are not refusing.
 *
 * ## Why the routes that NAME a parameter say the same thing
 *
 * Because a refusal that names a parameter is read as a sentence ABOUT that parameter, and
 * two sentences about the same kind of thing that say it in two ways leave the reader
 * guessing which one is the rule. The routes that name a parameter build the same subject —
 * the parameter and its name— and the same verb, and the sentence around them is the one
 * every refusal is built from.
 *
 * ## Why the refusal is PRINTED here
 *
 * Because the place that knows WHY a request was refused is the place that says it. The branch
 * that owns a run turns a [CommandRefused] into an exit code and prints nothing, so a refusal
 * that does not print here reaches the operator as the code 2 and an empty stderr.
 *
 * ## What the sentence does NOT carry
 *
 * The VALUE the caller delivered, and the CONTENT of the snapshot that carries it: neither
 * the values the snapshot delivers nor the schema it speaks. The value is the caller's own
 * text, and a refusal that echoed it would publish it to whoever reads the refusal. The NAME
 * of the parameter, the WORD of the rule and the FILE the operator has to fix are what the
 * operator needs.
 */
internal object ParameterRefusal {

    /**
     * The refusal of the parameters of a run against the DECLARATION of the pipeline.
     *
     * The [RunInputsRefusal] is the TYPED answer of the authority that checked the values, and
     * its [RunInputsRefusal.reason] is the WORD of the rule that broke.
     */
    fun againstDeclaration(refusal: RunInputsRefusal): Nothing {
        val name = refusal.parameterName()
        refuse(
            head = if (name == null) HEAD_OF_THE_PARAMETERS else "the parameter '$name' is",
            reason = refusal.reason,
            detail = refusal.detail,
        )
    }

    /**
     * The refusal of the export of a parameter to the ENVIRONMENT of the steps.
     *
     * The [ParameterEnvironmentOutcome.Refused] is the TYPED answer of the authority that
     * exported the values, and its [ParameterEnvironmentOutcome.Refused.reason] is the WORD of
     * the rule that broke.
     */
    fun againstEnvironment(refusal: ParameterEnvironmentOutcome.Refused): Nothing =
        refuse(
            head = "the parameter '${refusal.parameter}' is",
            reason = refusal.reason,
            detail = refusal.detail,
        )

    /**
     * The refusal of the options of a parameter.
     *
     * The [OptionRefusal] is the TYPED answer of the resolution that asked a provider, and
     * its [OptionRefusal.reason] is the WORD of the rule that broke. The refusal names the
     * parameter and never the value: an option that went stale is a value the caller
     * delivered, and the sentence that refuses it must not publish it.
     */
    fun againstOptions(refusal: OptionRefusal): Nothing =
        refuse(
            head = "the parameter '${refusal.parameter}' is",
            reason = refusal.reason,
            detail = refusal.detail,
        )

    /**
     * The refusal of a run whose parameters came from two places at once.
     *
     * A snapshot and an option that both carry parameters is not a value that does not fit: it
     * is a run whose values have no single origin, and the WORD names that fact. The word is
     * this module's own, because the two places are a fact of the invocation and not of any
     * declaration.
     */
    fun fromTwoPlaces(): Nothing =
        refuse(
            head = HEAD_OF_THE_PARAMETERS,
            reason = "the-parameters-were-given-twice",
            detail = "a snapshot and an option both carry parameters, and the values of a run " +
                "come from one place",
        )

    /**
     * The refusal of the SNAPSHOT that carries the parameters of a run.
     *
     * The snapshot is read before the run starts, and a snapshot this build cannot read
     * refuses the run: the word of the rule and the file the operator has to fix are what the
     * operator reads, and the content of the snapshot is not among them.
     */
    fun againstSnapshot(refusal: RunInputsSnapshotRefusal): Nothing =
        refuse(
            head = HEAD_OF_THE_SNAPSHOT,
            reason = refusal.reason,
            detail = refusal.detail,
        )

    /**
     * The refusal of the interactive session that answers the parameters of a run.
     *
     * The subject is the parameters of the run, like every other refusal of this carrier:
     * there are no parameters to refuse when the invocation could not ask for them, and the
     * WORD of the rule says that the session is the thing that could not answer.
     */
    fun againstInteractive(refusal: InteractiveRefusal): Nothing =
        refuse(
            head = HEAD_OF_THE_PARAMETERS,
            reason = refusal.reason,
            detail = refusal.detail,
        )

    /**
     * The refusal of the DESCRIPTION of the parameters of a script.
     *
     * The [reason] is the WORD the describer declared and the [detail] is what it said
     * about it. The description is a product of the engine and not of the caller, so its
     * refusal is about the script and not about a parameter.
     */
    fun againstDescription(reason: String, detail: String): Nothing =
        refuse(
            head = HEAD_OF_THE_PARAMETERS,
            reason = reason,
            detail = detail,
        )

    /**
     * The sentence the operator reads, and the exit the refusal means.
     *
     * The head is what the refusal is ABOUT —the parameter it names, the parameters of the
     * run, or the snapshot of the parameters— and it carries the verb that agrees with it.
     * The exit is the case of the taxonomy that owns a request the product did not understand,
     * and the sentence carries the word of the rule and the detail that says which rule it was:
     * the facts the operator needs to fix the request, and none of them is a value.
     */
    private fun refuse(head: String, reason: String, detail: String): Nothing {
        val message = "$head refused: $reason ($detail)"
        System.err.println("Error: $message")
        throw CommandRefused(CliExit.InvalidArgument(message = message))
    }

    /**
     * The head of the sentence of a refusal about the parameters of the run as a whole.
     *
     * The verb belongs to the head because the head is the subject of the sentence and the
     * subject decides the verb: the parameters of a run are refused, a parameter is refused,
     * and the snapshot of the parameters is refused.
     */
    private const val HEAD_OF_THE_PARAMETERS: String = "the parameters of the run are"

    /** The head of the sentence of a refusal about the snapshot that carries the parameters. */
    private const val HEAD_OF_THE_SNAPSHOT: String = "the snapshot of the parameters is"

    /**
     * The NAME of the parameter the refusal names, or null when it names none.
     *
     * A refusal about the DECLARATION as a whole — a declaration the product cannot check
     * against — has no parameter of its own to name, and it says so instead of inventing one.
     *
     * ## Why the CONDITIONAL refusals name the parameter that DECLARES them
     *
     * Because a condition of a parameter is a rule ABOUT that parameter: the parameter that
     * reads a name nobody declares, the parameter whose comparison can never relate its two
     * sides and the parameter whose condition does not hold are the three the operator has to
     * fix, and the name each refusal carries is the one of the declaration that states it.
     * The names a condition READS are the subject of the sentence the authority writes, not
     * the subject of the refusal.
     *
     * ## Why a CYCLE names no parameter
     *
     * Because a cycle has no single parameter to name: it is the set of declarations that
     * depend on each other, and the refusal carries that set in its own detail. Naming one of
     * them would point the operator at a declaration that is not the defect.
     */
    private fun RunInputsRefusal.parameterName(): String? = when (this) {
        is RunInputsRefusal.TheDeclarationIsNotLegal -> null
        is RunInputsRefusal.TheNameIsNotLegal -> parameter
        is RunInputsRefusal.TheNameIsReserved -> parameter
        is RunInputsRefusal.TheParameterIsUnknown -> parameter
        is RunInputsRefusal.TheParameterIsMissing -> parameter
        is RunInputsRefusal.TheValueHasTheWrongType -> parameter
        is RunInputsRefusal.TheConstraintIsNotLegal -> parameter
        is RunInputsRefusal.TheDefaultBreaksAConstraint -> parameter
        is RunInputsRefusal.TheValueBreaksAConstraint -> parameter
        is RunInputsRefusal.TheConditionReferencesAnUndeclaredParameter -> parameter
        is RunInputsRefusal.TheConditionComparesIncompatibleTypes -> parameter
        is RunInputsRefusal.TheConditionFormsACycle -> null
        is RunInputsRefusal.TheParameterIsInactive -> parameter
        is RunInputsRefusal.TheOptionsWereNotResolved -> parameter
        is RunInputsRefusal.TheOptionIsStale -> parameter
    }
}
