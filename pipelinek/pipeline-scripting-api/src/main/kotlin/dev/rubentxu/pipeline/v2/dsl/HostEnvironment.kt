package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.MapRuntimeConfig
import dev.rubentxu.pipeline.v2.domain.RuntimeConfig

/**
 * The answer a host lookup gives for one name: the value it holds, or the
 * statement that it holds none.
 *
 * ## Why the empty text is [Defined]
 *
 * A variable set to the empty text and a variable that was never set are two
 * different facts about the machine, and a reader that cannot tell them apart
 * branches on a guess: the first answers `""` because that is its value, the
 * second answers [Missing] because there is nothing to answer. Only the
 * absence of an answer is [Missing]; every answer the port gives, however
 * empty, is [Defined].
 */
internal sealed interface HostVariable {

    /** The host holds [value] for the name — possibly the empty text. */
    data class Defined(val value: String) : HostVariable

    /** The host holds nothing for the name. */
    data object Missing : HostVariable
}

/**
 * The owner of the host lookup: the one place that decides, for a variable
 * or a property name, whether the host defines it.
 *
 * The scopes ask this object instead of the port ([RuntimeConfig]) directly,
 * so the port's `null` — its spelling of "not defined" — is translated into
 * [HostVariable.Missing] here, once, next to the read that consumes it. The
 * adapters behind the port (the system adapter in production, the map
 * adapter in tests) are never imposed on a scope: a scope reads a decision,
 * not a `System` call.
 *
 * ## Why an absent property keeps the caller's default, untouched
 *
 * The two-argument [property] answers that default when the property is
 * [HostVariable.Missing] and the defined value when it is defined — the
 * empty text included. The answer is decided from the one-argument lookup
 * and the caller's own argument: nothing here writes a system property or an
 * environment variable, in the branch that defines and in the branch that
 * defaults, so a read cannot change the host it only meant to ask.
 *
 * ## What a failure of the port means
 *
 * The port's contract for a missing name is `null`, never an exception. A
 * port that throws is outside that contract, and this object lets the
 * failure reach the reader instead of inventing a [HostVariable.Missing] or
 * a default the host never gave: a fabricated absence would be
 * indistinguishable from a measured one.
 */
internal class HostEnvironment(private val config: RuntimeConfig) {

    /** The host's answer for the environment variable [name]. */
    fun variable(name: String): HostVariable =
        config.env(name)?.let { HostVariable.Defined(it) } ?: HostVariable.Missing

    /** The value of the environment variable [name], or `null` when it is [HostVariable.Missing]. */
    fun env(name: String): String? =
        (variable(name) as? HostVariable.Defined)?.value

    /** The host's answer for the system property [name]. */
    fun property(name: String): HostVariable =
        config.property(name)?.let { HostVariable.Defined(it) } ?: HostVariable.Missing

    /**
     * The value of the system property [name] when the host defines it —
     * the empty text included — and [default] when it does not.
     */
    fun property(name: String, default: String): String =
        when (val found = property(name)) {
            is HostVariable.Defined -> found.value
            HostVariable.Missing -> default
        }

    /** The operating system name the host reports, through the port. */
    fun osName(): String = config.osName()

    /** The working directory the host reports, through the port. */
    fun userDir(): String = config.userDir()
}

/**
 * Stub RuntimeConfig used as a default when the DSL is constructed without
 * one. It answers nothing it does not know: no variable, no property, and no
 * platform.
 *
 * The platform it reports is the EMPTY name, and the canonical classification
 * of an empty name is "not a Unix-like platform": a port that has no platform
 * to report cannot answer that the machine is one. So a script built without
 * a port behind it takes the branch that is not the Unix one, and `pwd()`
 * answers the sentinel `<workspace>` as it always does.
 *
 * The answers are read through [HostEnvironment] over an empty config, so
 * the decision of defined against missing has the one owner above and this
 * stub carries none of its own.
 *
 * Production callers must pass an explicit config; see the [pipeline]
 * overload that accepts a [RuntimeConfig].
*/
internal object StubRuntimeConfig : RuntimeConfig {
    private val host: HostEnvironment = HostEnvironment(MapRuntimeConfig.empty())

    override fun env(name: String): String? = host.env(name)

    override fun property(name: String): String? =
        (host.property(name) as? HostVariable.Defined)?.value

    override fun property(name: String, default: String): String = host.property(name, default)

    override fun osName(): String = host.osName()

    override fun userDir(): String = host.userDir()
}
