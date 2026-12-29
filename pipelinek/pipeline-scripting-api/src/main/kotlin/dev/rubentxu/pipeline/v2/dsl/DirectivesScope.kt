package dev.rubentxu.pipeline.v2.dsl

/**
 * Receiver scope for the `directives { }` block inside a stage
 * Pure data construction: each entry records a directive key plus its opaque
 * encoded arguments. No registry, no decoding, no effects — the canonical
 * coordinator performs admission against the DirectiveRegistry before the
 * stage starts, and an unresolved key fails the run closed.
*/
@StepDslMarker
class DirectivesScope {
    private val declared = mutableListOf<dev.rubentxu.pipeline.v2.domain.StageDirective>()

    /**
     * Declares one directive by its open-world key.
     * @param key Namespaced directive key (e.g. `"acme.lock"`). Must be a
     *   literal or a locally computed name; the key is ROUTED BY VALUE, so the
     *   engine never learns concrete keys. Blank keys are rejected here, at
     *   construction, exactly like every other carrier.
     * @param encodedArguments Opaque payload in the directive's own codec
     *   shape; decoded only by the definition that owns the key.
*/
    fun directive(key: String, encodedArguments: String = "{}") {
        declared += dev.rubentxu.pipeline.v2.domain.StageDirective(key, encodedArguments)
    }

    /**
     * The typed `when` gate, as a first-class convenience.
     * The generic [directive] entry point stays available and unchanged; this
     * only removes the need for an author to hand-encode the predicate. It
     * constructs data and nothing else: the verdict is reached by the durable
     * coordinator before the stage body runs.
*/
    fun whenGate(predicate: dev.rubentxu.pipeline.v2.domain.directive.WhenPredicate) {
        directive(
            key = dev.rubentxu.pipeline.v2.domain.directivekey.WHEN_DIRECTIVE_KEY.value,
            encodedArguments =
                dev.rubentxu.pipeline.v2.domain.directive.WhenPredicateEncoder.encode(predicate),
        )
    }

    /** Jenkins-familiar shorthand: gate on an exact variable value. */
    fun whenEnvIs(variable: String, expected: String) {
        whenGate(dev.rubentxu.pipeline.v2.domain.directive.WhenPredicate.VariableEquals(variable, expected))
    }

    /**
     * Gate on a variable being set and non-empty.
     *
     * @throws IllegalArgumentException when this scope was opened by a
     *   block that carries steps, because a declaration of the stage has no
     *   authority there
     */
    fun whenEnvPresent(variable: String) {
        whenGate(dev.rubentxu.pipeline.v2.domain.directive.WhenPredicate.VariablePresent(variable))
    }

    fun build(): List<dev.rubentxu.pipeline.v2.domain.StageDirective> = declared.toList()
}
