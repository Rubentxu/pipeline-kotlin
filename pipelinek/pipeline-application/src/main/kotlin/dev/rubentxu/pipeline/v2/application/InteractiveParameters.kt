package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.domain.option.OptionResolution
import dev.rubentxu.pipeline.v2.domain.option.OptionResolver
import dev.rubentxu.pipeline.v2.domain.option.ResolvedOptions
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
 *
 * ## When the session refuses BEFORE it asks
 *
 * A parameter whose texts come from a provider is asked about only when a provider this
 * build authorizes can answer for it. The authorization is checked against the registry of
 * [OptionProviderComposition.authorized] —the same registry a non-interactive run resolves
 * against— in the two moments a value can demand it: a value the run already carries is
 * resolved before the judge is asked, and a parameter the judge is about to demand is
 * checked before the operator is asked for it. A session that prompted first and refused
 * after would ask the operator —perhaps for a secret— a question no answer could satisfy.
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
        val registry = OptionProviderComposition.authorized()
        val prompts = ParameterPrompts.of(descriptor).associateBy { it.name }
        val values = LinkedHashMap(delivered)
        while (true) {
            val options = resolvableOptions(declaration, values, registry)
            when (val outcome = RunInputs.of(declaration, values, options)) {
                is RunInputsOutcome.Accepted -> return values
                is RunInputsOutcome.Refused -> {
                    val refusal = outcome.refusal
                    if (refusal !is RunInputsRefusal.TheParameterIsMissing) {
                        ParameterRefusal.againstDeclaration(refusal)
                    }
                    val name = refusal.parameter
                    refuseWhenDemandHasNoProvider(declaration, name, registry)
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
     * The options in effect for the values the session already carries, or the refusal.
     *
     * A round whose values break a LOCAL rule resolves nothing: the judge is asked with
     * no options in effect, and it answers the local refusal —a missing parameter to ask
     * for, or a type, name or activation refusal to end the session with— before any
     * provider is touched. Only a round the local rules let through asks a provider.
     *
     * Only a parameter whose value AND whose dependencies the effective values already
     * carry is resolved in this round: a dependency the judge is about to demand is asked
     * for first, and resolving its dependent before it exists would refuse the run for a
     * value the session has not had the chance to ask. A parameter the run does not carry
     * is not resolved and not authorized here either —the resolver skips it— so an
     * inactive or absent optional parameter never refuses the session. The refusal, when
     * resolution gives one, is the engine's word through [ParameterRefusal.againstOptions],
     * and it is raised before the operator is asked anything in this round.
     */
    private fun resolvableOptions(
        declaration: List<ParameterSpec>,
        values: Map<String, String>,
        registry: OptionProviderRegistry,
    ): ResolvedOptions {
        if (RunInputs.localRefusal(declaration, values) != null) return ResolvedOptions.EMPTY
        val effective = OptionParameters.effectiveValues(declaration, values)
        val inScope = declaration.filter { spec ->
            val source = spec.options ?: return@filter true
            spec.name in effective && source.dependencies.all { it.parameter in effective }
        }
        return when (val resolution = OptionResolver.resolveAll(inScope, effective, registry)) {
            is OptionResolution.Available -> resolution.options
            is OptionResolution.Refused -> ParameterRefusal.againstOptions(resolution.refusal)
        }
    }

    /**
     * The refusal of a demanded parameter whose provider this build does not authorize.
     *
     * The judge named [name] as missing, so the session is about to ask the operator for
     * it: if the parameter takes its texts from a provider nobody registered, the session
     * refuses BEFORE asking —with the engine's word— because a prompt could not offer a
     * set nobody can resolve, and the answer could never be admitted. A parameter that
     * takes its texts from an authorized provider is asked as any other is.
     */
    private fun refuseWhenDemandHasNoProvider(
        declaration: List<ParameterSpec>,
        name: String,
        registry: OptionProviderRegistry,
    ) {
        val source = declaration.firstOrNull { it.name == name }?.options ?: return
        if (registry.providerOf(source.providerId) == null) {
            ParameterRefusal.againstOptions(
                OptionRefusal.TheProviderIsNotAuthorized(name, source.providerId),
            )
        }
    }
}
