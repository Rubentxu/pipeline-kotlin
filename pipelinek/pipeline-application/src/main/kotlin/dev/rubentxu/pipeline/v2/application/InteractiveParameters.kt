package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import dev.rubentxu.pipeline.v2.domain.option.OptionResolution
import dev.rubentxu.pipeline.v2.domain.option.OptionResolver
import dev.rubentxu.pipeline.v2.dsl.OptionParameters
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsOutcome
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import kotlinx.serialization.json.JsonObject

/**
 * The session that answers the parameters of a run.
 *
 * ## What decides what is asked
 *
 * The JUDGE, and nothing else. The session asks the judge which parameter is missing, asks
 * the operator for it ONCE, and asks the judge again: a parameter whose activity condition
 * does not hold is not part of the run and the judge never demands it, and a parameter whose
 * obligation depends on a condition is demanded exactly when that condition holds over the
 * values the run carries so far. The session never evaluates a condition of its own: a
 * second judge would be a second answer about the same declaration.
 *
 * ## What judges the value that was typed
 *
 * The same judge, through the same entry point a run uses ([RunInputs.of]). A value that
 * does not fit the type of its parameter, or that breaks a declared constraint, is refused
 * with the WORD the judge declares — and the word is not the session's to invent.
 *
 * ## Why the operator is asked ONCE
 *
 * Because a value the judge refused is not a value that another try fixes: the session ends
 * with the refusal, and the operator reads the WORD of the rule that broke. A session that
 * asked again would ask the same question twice, and the second answer would be judged by
 * the same judge that already refused the first one.
 *
 * ## What the session returns
 *
 * The values the run is started with: the ones the invocation delivered plus the answers.
 */
internal object InteractiveParameters {

    /**
     * The values the run is started with.
     *
     * @param declaration the parameters the script declares
     * @param descriptor the descriptor those parameters are described by
     * @param delivered the values the invocation already delivered
     * @param source where the answers come from
     * @throws CommandRefused when the judge refuses the declaration, the answers or the values
     */
    fun answer(
        declaration: List<ParameterSpec>,
        descriptor: JsonObject,
        delivered: Map<String, String>,
        source: ParameterAnswerSource,
    ): Map<String, String> {
        refuseUnanswerableOptions(declaration, delivered)
        val prompts = ParameterPrompts.of(descriptor).associateBy { it.name }
        val values = LinkedHashMap(delivered)
        while (true) {
            when (val outcome = RunInputs.of(declaration, values)) {
                is RunInputsOutcome.Accepted -> return values
                is RunInputsOutcome.Refused -> {
                    val refusal = outcome.refusal
                    if (refusal !is RunInputsRefusal.TheParameterIsMissing) {
                        ParameterRefusal.againstDeclaration(refusal)
                    }
                    val name = refusal.parameter
                    // The descriptor carries one property per declared parameter, so the
                    // judge cannot demand a parameter it does not describe. The fallback
                    // names the parameter and nothing else: a question without the
                    // explanation of its parameter is still a question about that
                    // parameter, and a session that crashed instead of asking would
                    // answer nobody.
                    val prompt = prompts[name] ?: ParameterPrompt(name)
                    val answer = source.answer(prompt)
                        ?: ParameterRefusal.againstDeclaration(refusal)
                    values[name] = answer
                }
            }
        }
    }

    /**
     * The refusal of a declaration whose options no provider of this build can answer.
     *
     * The session refuses BEFORE it asks the operator: a parameter that takes its texts from
     * a provider carries a reference to that provider and never the texts it offers, so a
     * prompt could not offer a set nobody can resolve. The resolution is the engine's own,
     * with the registry this build has, and the refusal is the engine's word.
     */
    private fun refuseUnanswerableOptions(
        declaration: List<ParameterSpec>,
        delivered: Map<String, String>,
    ) {
        val effective = OptionParameters.effectiveValues(declaration, delivered)
        val resolution = OptionResolver.resolveAll(declaration, effective, OptionProviderRegistry.EMPTY)
        when (resolution) {
            is OptionResolution.Available -> Unit
            is OptionResolution.Refused -> ParameterRefusal.againstOptions(resolution.refusal)
        }
    }
}
