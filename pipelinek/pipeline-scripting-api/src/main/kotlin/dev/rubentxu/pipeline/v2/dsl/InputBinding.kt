package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The owner of the binding between the declaration and the values a run delivered.
 *
 * [PipelineScope] collects the declaration while the script runs and performs the
 * effects — it builds the plan and hands a reader to every stage. This class owns
 * the seam between that declaration and the [PipelineInputs] of the run: which
 * delivered values the reads answer from, and what a read that finds none of them
 * means. The caller performs the effect, so a second copy of the binding cannot
 * grow beside this one.
 *
 * ## Why absent, empty and false stay apart
 *
 * The delivered values are a map, and the map keeps the cases apart on its own:
 * a name with no key was not delivered, and a name with the empty text was
 * delivered as exactly that text. Only a missing key is absence; every written
 * value, however empty or false, is a value the read answers. What a delivered
 * value or a declared default resolves to — the typed case, the refusal, the
 * absent parameter — is still decided by the one rule in [RunInputs]; this binding
 * only owns which map that rule reads.
 *
 * ## Why the declaration arrives as a provider
 *
 * A read happens while the plan is built, and the declaration grows while the
 * block runs. The provider is asked at the moment of the read, so the read sees
 * the declaration collected so far: a parameter written after the read is not
 * declared while the read happens.
 */
internal class InputBinding(
    private val declaration: () -> List<ParameterSpec>,
) {
    /**
     * The values the run delivered, by parameter name.
     *
     * Empty until [bind] is called, and never filled with a declared default: the
     * defaults belong to the declaration and are applied by the read.
     */
    private var delivered: Map<String, String> = emptyMap()

    /**
     * Binds the values the run was given.
     *
     * The map replaces any values bound before it. [PipelineInputs] already holds
     * a copy the caller cannot change afterwards, so the binding keeps it as it is.
     */
    fun bind(inputs: PipelineInputs) {
        delivered = inputs.values
    }

    /**
     * The read of these bound values over the declaration collected so far.
     *
     * This is the reader a [PipelineScope] hands to its stages, so a stage reads
     * the same values the pipeline reads and not a second copy.
     */
    fun reader(): ParameterReader = ParameterReader(declaration, delivered)

    /**
     * The typed value of the declared parameter [name] bound by this binding.
     *
     * @throws IllegalArgumentException when [name] is not declared, or when its
     *   effective value does not fit the declared type
     */
    fun value(name: String): ParameterValue = reader().value(name)

    /**
     * The text of the declared parameter [name] as the environment view answers
     * it, or null when [name] is not declared or is absent.
     *
     * An empty text answers `""` here, and only absence answers null.
     */
    fun environmentValue(name: String): String? = reader().environmentValue(name)
}
