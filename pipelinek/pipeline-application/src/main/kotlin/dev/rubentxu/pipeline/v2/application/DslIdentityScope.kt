package dev.rubentxu.pipeline.v2.application

/**
 * The normalization that turns a DSL name into an identity token.
 *
 * It is deliberately lossy —lower case, and every run of non-alphanumerics becomes a
 * single dash— and it is NOT injective: `build+test`, `build test` and `build_test` all
 * normalize to `build-test`. [IdentityScope] is the piece that refuses to let two
 * DIFFERENT names share one token.
 */
internal fun stableToken(value: String): String = value
    .trim()
    .lowercase()
    .replace(Regex("[^a-z0-9]+"), "-")
    .trim('-')
    .ifBlank { error("DSL names must contain at least one alphanumeric character: '$value'") }

/**
 * The identity scope of a set of siblings: the names that live under the same parent and
 * therefore mint their identities into the same parent token.
 *
 * The compiler is the authority that MINTS identities, so it is also the place where a
 * collision has to be caught: two different names that normalize to the same token would
 * mint the SAME [dev.rubentxu.pipeline.v2.domain.StageId] or
 * [dev.rubentxu.pipeline.v2.domain.StepId], and the durable journal records that identity
 * as the step's own name — so the two steps would be indistinguishable after the fact.
 *
 * The scope REFUSES that collision at compile time, naming both original names and the
 * trajectory where they collided. It refuses only between DIFFERENT names: the same name
 * repeated in one body is legitimate, and the occurrence counter already tells those
 * siblings apart.
 *
 * The IR validator keeps its own, independent check on the IR it receives; this scope is
 * the compiler's, and it exists so that the collision is caught where the identity is
 * born — with a diagnostic that names the two names — instead of downstream.
 *
 * RESUME COMPATIBILITY. The refusal changes NOTHING about the identities that do not
 * collide: the id scheme, `COMPILER_VERSION` and the `definitionId` are untouched, and
 * the tokens themselves are the same tokens as before. Every pipeline that compiles
 * today therefore keeps its ids byte-identical, and a durable journal written by an
 * earlier run resumes against them unchanged. That is why the answer to a collision is
 * to REFUSE the pipeline and not to renumber it: an injective id scheme would have
 * moved the id of every colliding pipeline and, with `COMPILER_VERSION` inside the
 * `definitionId`, its definition digest too.
 */
internal class IdentityScope(private val trajectory: String) {
    private val origins = mutableMapOf<String, String>()

    /**
     * The identity token of [original] inside this scope.
     *
     * @throws IllegalStateException when a DIFFERENT name already owns that token.
     */
    fun tokenFor(original: String): String {
        val token = stableToken(original)
        val owner = origins.putIfAbsent(token, original)
        if (owner != null && owner != original) {
            error(
                "DSL names '$owner' and '$original' normalize to the same identity token " +
                    "'$token' in $trajectory: two different names cannot share one identity. " +
                    "Rename one of them.",
            )
        }
        return token
    }
}
