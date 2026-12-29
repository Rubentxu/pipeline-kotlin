package dev.rubentxu.pipeline.v2.dsl

/**
 * The rule that combines the variables a PIPELINE declares with the ones a
 * STAGE declares.
 *
 * ## One rule and one home
 *
 * The rule is the same for the READ and for the PLAN: the declaration of the
 * stage wins for the names it declares, and the declaration of the pipeline
 * is there for the names it does not. Two answers to one rule are two rules
 * that can drift, and the drift shows up as a stage that reads one value and
 * runs with another.
 *
 * ## What `null` means
 *
 * `null` means "nothing is declared here", and it is a different statement
 * from "declared as empty": the first leaves the variables to the layer
 * beneath it, and the second is a value that says nothing.
 */
internal object DeclaredVariables {

    /**
     * The variables of a stage: the ones the pipeline declares, with the ones
     * the stage declares winning over them, name by name.
     */
    fun merged(pipeline: Map<String, String>?, stage: Map<String, String>?): Map<String, String>? = when {
        pipeline == null -> stage
        stage == null -> pipeline
        else -> pipeline + stage
    }
}
