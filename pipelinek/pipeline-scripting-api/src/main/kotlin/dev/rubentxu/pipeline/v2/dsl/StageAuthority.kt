package dev.rubentxu.pipeline.v2.dsl

/**
 * The rule that a declaration of the STAGE is refused inside a block that
 * carries steps.
 *
 * ## Why an OBJECT and not a member of the scope
 *
 * Because the promise of the refusal has to be VISIBLE from every function
 * that makes it, and the guard that measures the promises
 * (`check-kdoc-throws.py`) follows a call by RECEIVER: a call on a type it
 * knows reaches the members of that type, while a call on the scope that
 * received the declaration reaches only the members of THAT scope — and the
 * scope that holds the rule is declared in another file. The rule therefore
 * lives in an object of its own, and every declaration that has to refuse
 * calls it by its name.
 */
internal object StageAuthority {

    /**
     * Refuses [declaration] when the scope that received it was opened by a
     * block that carries steps.
     *
     * The refusal happens HERE, where the declaration is written, and BEFORE
     * the scope is mutated: a declaration that is refused leaves nothing
     * behind, and no step of the block is admitted.
     *
     * @param openingBlock the name of the block that opened the scope, or
     *   `null` when the scope IS the stage
     * @param declaration the name of the declaration that is refused, as the
     *   author wrote it
     * @throws IllegalArgumentException when the scope was opened by a block
     *   that carries steps
     */
    fun require(openingBlock: String?, declaration: String) {
        val block = openingBlock ?: return
        throw IllegalArgumentException(
            "`$declaration` belongs to the STAGE, and it is refused inside `$block { }`: a " +
                "block that carries steps has no authority over the stage. Declare " +
                "`$declaration` in the body of the stage, outside every block.",
        )
    }
}
