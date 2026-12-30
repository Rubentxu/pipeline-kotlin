package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.scm.CheckoutSpec
import dev.rubentxu.pipeline.v2.domain.scm.GitRemotePolicy
import dev.rubentxu.pipeline.v2.domain.scm.GitScm
import dev.rubentxu.pipeline.v2.domain.scm.Scm

/**
 * The checkout family of the stage scope: the builders that declare a
 * checkout step and the pure builder that hands out its carrier.
 *
 * The members of [StageScopeCore] keep their signatures and their values by
 * default, because the synthetics that carry those values are bound to the
 * class that declares them; the bodies live here, grouped by the step family
 * they construct, and receive the two pieces of stage state they touch.
 */
internal object ScmStepBuilders {

    /** Declares the checkout of [scm] in [sequence]. */
    fun checkout(sequence: StepSequence, scm: Scm) {
        sequence.declare(StepArguments.checkout(scm))
    }

    /**
     * Marks [spec] consumed in [carrierRegistry] and declares its checkout.
     *
     * The carrier itself is marked, not the `scm` inside it, so the admission
     * gate sees the consumption of the exact object [StageScopeCore.scmGit]
     * handed out.
     */
    fun checkout(sequence: StepSequence, carrierRegistry: CarrierRegistry, spec: CheckoutSpec) {
        carrierRegistry.markConsumed(spec)
        checkout(sequence, spec.scm)
    }

    /**
     * Builds the carrier of a git checkout and registers it as must-consume.
     *
     * Emits nothing: `git` is defined as `checkout(scmGit(..))`, so emitting
     * here as well would make one checkout produce two steps.
     */
    fun scmGit(
        carrierRegistry: CarrierRegistry,
        url: String,
        branch: String,
        credentialsId: CredentialsId?,
        changelog: Boolean,
        poll: Boolean,
        relativeTargetDir: String,
    ): CheckoutSpec {
        require(url.isNotBlank()) { "Missing required parameter: url" }
        // The remote is checked HERE, where the author is, and again where the argv is
        // built. git reads an argument that starts with `-` as an OPTION, so a remote
        // shaped like `--upload-pack=…` is an instruction to run a program, not a
        // repository to fetch. Refusing it while the pipeline is being written means the
        // refusal names the mistake before anything runs, and nothing is left half done.
        GitRemotePolicy.requireSafeRemote(url, branch)
        // The carrier is registered as MUST_CONSUME. `checkout(..)` marks
        // it consumed. Nothing else in this file names a builder, so a future
        // PURE_BUILDER inherits the gate by registering the same way.
        val carrier = CheckoutSpec(GitScm(url, branch, credentialsId, changelog, poll, relativeTargetDir))
        carrierRegistry.register(carrier, "scmGit")
        return carrier
    }

    /**
     * The consuming shape: builds the carrier and routes it to [checkout].
     */
    fun git(
        sequence: StepSequence,
        carrierRegistry: CarrierRegistry,
        url: String,
        branch: String,
        credentialsId: CredentialsId?,
        changelog: Boolean,
        poll: Boolean,
    ) {
        // `git(..)` is the consuming shape: it builds the carrier AND routes it
        // to `checkout`, so the carrier is marked consumed here. Reading
        // `..scm` is the consumption, not a separate statement.
        checkout(sequence, carrierRegistry, scmGit(carrierRegistry, url, branch, credentialsId, changelog, poll, "."))
    }
}
