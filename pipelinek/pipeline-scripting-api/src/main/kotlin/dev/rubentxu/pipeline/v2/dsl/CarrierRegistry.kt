package dev.rubentxu.pipeline.v2.dsl

/**
 * The MUST_CONSUME carriers registered in a STAGE, and their consumptions.
 *
 * The registry is a STAGE's, not a scope's: `retry`, `dir`,
 * `withCredentials`, `slot`, `catchError` and the rest are lexical blocks of
 * one stage, and the admission point of the gate is the stage. A nested scope
 * therefore SHARES the stage's registry by reference.
 *
 * WHY A CLASS AND NOT A `var` MAP: the map is the RULE, and the rule must not
 * be replaceable from outside — a `var MutableMap` invites a silent
 * `registry = LinkedHashMap()` that drops every registration without any
 * visible symptom. The holder owns the map, exposes only the four operations
 * the gate needs, and the scope only holds a reference to the holder.
 */
internal class CarrierRegistry {

    /**
     * A key that identifies a carrier by REFERENCE, not by value.
     *
     * WHY NOT A PLAIN KEY: the carriers are `data class`es (`CheckoutSpec`
     * wraps `GitScm`), so two carriers built by two calls with the same
     * arguments are EQUAL. A map keyed by equality therefore holds ONE entry
     * for two distinct carriers: consuming one removes that entry, and the
     * other carrier -- discarded -- is never refused. Two `scmGit` calls with
     * the same URL, of which only one is consumed, is exactly that case, and
     * the author would get one checkout where they asked for two.
     *
     * WHY A WRAPPER AND NOT `IdentityHashMap`: the obligations are read back
     * in the diagnostic, and that diagnostic has to be REPRODUCIBLE. An
     * `IdentityHashMap` iterates in an unspecified order; a `LinkedHashMap`
     * keyed by this wrapper keeps the order in which the carriers were
     * produced, so the same stage always refuses in the same order.
     */
    private class IdentityKey(val carrier: Any) {
        private val identityHash = System.identityHashCode(carrier)

        override fun hashCode(): Int = identityHash

        override fun equals(other: Any?): Boolean =
            other is IdentityKey && other.carrier === carrier
    }

    private val unconsumed = LinkedHashMap<IdentityKey, String>()

    /** Records that [carrier] was produced by a pure builder and must be consumed. */
    fun register(carrier: Any, builderName: String) {
        unconsumed[IdentityKey(carrier)] = builderName
    }

    /** Marks [carrier] as consumed. */
    fun markConsumed(carrier: Any) {
        unconsumed.remove(IdentityKey(carrier))
    }

    /** True when no carrier is pending consumption. */
    fun isEmpty(): Boolean = unconsumed.isEmpty()

    /** The human-readable verdict: one clause per discarded carrier. */
    fun discardedDetail(): String = unconsumed.entries.joinToString(", ") { (_, name) ->
        "$name returned a value that was never used (discarded); its return value must be used, " +
            "e.g. by passing it to a consuming builder, or the builder must be called in statement position " +
            "for a builder that declares MAY_DISCARD"
    }
}
