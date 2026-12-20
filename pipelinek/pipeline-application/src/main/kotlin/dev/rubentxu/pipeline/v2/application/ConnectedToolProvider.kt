package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement

/**
 * The door the broker of one run opens to the tool releases of that run.
 *
 * The run asks through its broker; the broker judges the session token and then asks here. A
 * provider bound to one run answers for that run and no other: [acquire] names the run and the
 * acquisition ordinal it serves, [release] lets go of one acquisition by its idempotency key, and [close]
 * fails every ask of the run still waiting, because the run is over.
 */
internal interface ToolBrokerPort : AutoCloseable {

    /** Asks for a release satisfying [requirement] under the idempotency key [idempotencyKey]. */
    fun acquire(requirement: ToolRequirement, idempotencyKey: String, acquisitionOrdinal: Long): ToolResolution

    /** Releases the acquisition [idempotencyKey] holds; false when no such acquisition is held. */
    fun release(idempotencyKey: String): Boolean

    /** The run is over: its waiting asks fail and its held acquisitions are let go. */
    override fun close() {}
}

/**
 * The tool provider of ONE run whose releases are held by a connected controller.
 *
 * ## What it is bound to
 *
 * Every ask names the identity that started the run ([owner]), the provider session of that
 * identity ([provider]) and the run itself ([execution]). The requirement asked is the one a
 * `withTools` scope of that run declared, correlated with the acquisition ordinal the run
 * numbers it by, so a controller can show its operator which execution is asking and a repeated
 * ask after a lost answer returns the outcome already decided instead of acquiring twice. The
 * ordinal counts acquisitions within the run, so it is told apart from any attempt of an
 * execution. When [runDeadlineAtMillis] is known, no renewal of an ask outlives the run.
 *
 * ## What it never does
 *
 * It never falls back: a controller that denies, vanishes or is late is a named refusal, and
 * nothing here looks at the installations of this machine. Closing it fails the asks still
 * waiting for the run and queues the release of every acquisition it still held, so a run that
 * ends does not leave a question on the screen of the controller.
 */
internal class ConnectedToolProvider(
    private val asker: ToolAsker,
    private val owner: String,
    private val provider: String,
    private val execution: String,
    private val runDeadlineAtMillis: Long? = null,
) : ToolBrokerPort {

    override fun acquire(requirement: ToolRequirement, idempotencyKey: String, acquisitionOrdinal: Long): ToolResolution =
        asker.acquire(owner, provider, execution, acquisitionOrdinal, idempotencyKey, requirement, runDeadlineAtMillis)

    override fun release(idempotencyKey: String): Boolean =
        asker.releaseAcquisition(owner, provider, execution, idempotencyKey) is ProviderSessionOutcome.Accepted

    override fun close() {
        asker.releaseRun(owner, execution)
    }

    override fun toString(): String = "ConnectedToolProvider(provider=$provider, execution=$execution)"
}
