package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome

/**
 * The refusal of the parameters of a run, said ONCE, in the words the operator reads.
 *
 * ## What this is
 *
 * The ONE place where a refusal of the parameters of a run becomes a sentence: the NAME of the
 * parameter, the WORD of the rule that broke, and the sentence that says which rule it was.
 *
 * Two routes refuse the parameters of a run, and they refuse for different reasons: the check
 * of the delivered values against the DECLARATION of the pipeline, and the export of the
 * effective values to the ENVIRONMENT of the steps. Both go through here, so the two cannot
 * answer the same question with two different sentences.
 *
 * ## Why the refusal is PRINTED here
 *
 * Because the place that knows WHY a request was refused is the place that says it. The branch
 * that owns a run turns a [CommandRefused] into an exit code and prints nothing, so a refusal
 * that does not print here reaches the operator as the code 2 and an empty stderr.
 *
 * ## What the sentence does NOT carry
 *
 * The VALUE the caller delivered. The value is the caller's own text, and a refusal that echoed
 * it would publish it to whoever reads the refusal. The NAME of the parameter and the WORD of
 * the rule are what the operator needs to fix the request.
 */
internal object ParameterRefusal {

    /**
     * The refusal of the parameters of a run against the DECLARATION of the pipeline.
     *
     * The [RunInputsRefusal] is the TYPED answer of the authority that checked the values, and
     * its [RunInputsRefusal.reason] is the WORD of the rule that broke.
     */
    fun againstDeclaration(refusal: RunInputsRefusal): Nothing =
        refuse(
            parameter = refusal.parameterName(),
            reason = refusal.reason,
            detail = refusal.detail,
        )

    /**
     * The refusal of the export of a parameter to the ENVIRONMENT of the steps.
     *
     * The [ParameterEnvironmentOutcome.Refused] is the TYPED answer of the authority that
     * exported the values, and its [ParameterEnvironmentOutcome.Refused.reason] is the WORD of
     * the rule that broke.
     */
    fun againstEnvironment(refusal: ParameterEnvironmentOutcome.Refused): Nothing =
        refuse(
            parameter = refusal.parameter,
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
            parameter = refusal.parameter,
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
            parameter = null,
            reason = "the-parameters-were-given-twice",
            detail = "a snapshot and an option both carry parameters, and the values of a run " +
                "come from one place",
        )

    /**
     * The sentence the operator reads, and the exit the refusal means.
     *
     * The exit is the case of the taxonomy that owns a request the product did not understand,
     * and the sentence carries the name of the parameter and the word of the rule: the two facts
     * the operator needs to fix the request, and neither of them is the value.
     */
    private fun refuse(parameter: String?, reason: String, detail: String): Nothing {
        val message = if (parameter == null) {
            "the parameters of the run are refused: $reason ($detail)"
        } else {
            "the parameter '$parameter' is refused: $reason ($detail)"
        }
        System.err.println("Error: $message")
        throw CommandRefused(CliExit.InvalidArgument(message = message))
    }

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
