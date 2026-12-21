package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.option.OptionProvider
import dev.rubentxu.pipeline.v2.domain.option.OptionProviderRegistry
import java.util.ServiceConfigurationError
import java.util.ServiceLoader

/**
 * The ONE composition of the option providers a run may ask.
 *
 * ## What this is
 *
 * The single place where the registry every startup path resolves against is built: the
 * providers the DEPLOYMENT installed, discovered by [ServiceLoader] over the classpath of
 * this process, once. The interactive session, the check of a run's parameters and the
 * admission of the service all ask here, so the three cannot disagree about which provider
 * a declaration may name — and a second composition of the same set would be a second
 * answer about one fact.
 *
 * ## Why the discovery lives here and nowhere else
 *
 * Because the alternative was the registry being built by nobody: the session and the
 * check of a run each hard-coded the empty registry, so a declaration that named a provider
 * the deployment had installed was refused by a startup that never asked what was
 * installed. Building the set in one place is what makes the decision verifiable: in a
 * build whose deployment installs no provider the set is empty —an explicit decision of
 * that build, refused by name at admission— and in one that installs one the same code
 * authorizes exactly that one.
 *
 * ## Why it is built once
 *
 * Because the set is a fact of the PROCESS, not of the run: the classpath does not change
 * while the process lives, and a resume is a new process reading the same classpath, so it
 * reaches the same decision by construction rather than by a snapshot that would have to
 * agree with it.
 *
 * @throws IllegalStateException when an installed provider cannot be instantiated: a
 *   deployment that names a provider it cannot load has no registry to resolve against, and
 *   answering with a lesser set would hide the defect.
 * @throws IllegalArgumentException when two installed providers claim the same id, raised by
 *   [OptionProviderRegistry.of].
 */
internal object OptionProviderComposition {

    /** The providers this process authorizes, built once from what the deployment installed. */
    private val authorizedRegistry: OptionProviderRegistry by lazy { compose() }

    /**
     * The registry every startup path resolves its options against.
     *
     * The same registry on every call within a process: the volatile run, the durable run
     * and the interactive session of one invocation cannot disagree, and a resumed run —
     * another invocation reading the same classpath — rebuilds the same set.
     */
    fun authorized(): OptionProviderRegistry = authorizedRegistry

    /** Builds the authorized set from the providers the deployment installed on the classpath. */
    // The spread copies a handful of installed providers once per process; the registry's
    // only builder is vararg, so the copy is the construction, not a repeated cost.
    @Suppress("SpreadOperator")
    private fun compose(): OptionProviderRegistry {
        val installed = try {
            ServiceLoader.load(OptionProvider::class.java).toList()
        } catch (failure: ServiceConfigurationError) {
            throw IllegalStateException(
                "an option provider installed by this deployment could not be loaded: ${failure.message}",
                failure,
            )
        }
        return OptionProviderRegistry.of(*installed.toTypedArray())
    }
}
