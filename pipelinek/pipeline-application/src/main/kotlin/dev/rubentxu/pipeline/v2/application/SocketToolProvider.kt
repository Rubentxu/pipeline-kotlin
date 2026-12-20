package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolHandle
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.domain.tool.verificationRefusal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The tool provider of a supervised run: it asks the broker of its service.
 *
 * ## When it asks
 *
 * Only when a `withTools` scope acquires. Building the provider connects to nobody and
 * receives nothing: a run that never enters a tool scope never talks to the broker, and a run
 * that starts has no descriptor in its memory, its environment or its arguments.
 *
 * ## There is no other source behind it
 *
 * The provider has one source. When the broker refuses, does not answer or answers something
 * that is not its contract, the tool does not arrive and the scope that asked does not run;
 * nothing here looks at the installations of this machine, and the composition that chose this
 * provider does not fall back to them: a fallback would run the scope with a release nobody
 * chose for it.
 *
 * ## The ask, and its repetition
 *
 * Every acquisition is asked under a fresh idempotency key, numbered by the ordinal of the
 * acquisition within this run: each execution of a scope —a retry included— is a new ask with
 * a new key, and a repetition of the identical line after a lost answer is the same ask,
 * which the service answers with the outcome already decided instead of acquiring twice. The
 * ordinal counts acquisitions, so it is never the attempt of an execution. The exchange is
 * retried once on a transport failure, with the identical line: the key is what makes the
 * repetition safe. A timed-out exchange is repeated with the identical line while the budget
 * of this provider lasts, because a provider that renews its ask keeps the broker waiting past
 * one exchange window and each repetition rejoins the same ask instead of starting another.
 *
 * ## The verification
 *
 * A descriptor that arrives is verified here again before anything is handed over: it must be
 * the tool, version and pinned digest that were asked for, its directories and exports must
 * lie inside its root, and its directories must exist on this machine. A descriptor that
 * fails is refused with the named reason, exactly as a local installation that failed the
 * same check would be.
 *
 * ## The release
 *
 * Closing the handle sends the release of its acquisition and nothing else. The close never
 * throws: a release that could not be sent leaves the acquisition to be let go when the run
 * ends, and must not turn a finished scope into a failure.
 *
 * @param link how the run talks to the broker.
 * @param sessionToken the token of the session, or null when the run holds none; every ask is
 *   then refused as an unreachable broker.
 * @param maxWaitMillis how long one ask may keep rejoining the broker across timed-out
 *   exchanges; the default is the longest ask a tool session allows.
 */
internal class SocketToolProvider(
    private val link: CredentialBrokerLink,
    private val sessionToken: String?,
    private val maxWaitMillis: Long = ToolProviderLimits().maxAskMillis,
) : ToolProvider {

    /** How many acquisitions this run has asked for: the ordinal the next ask carries. */
    private val acquisitions = AtomicLong(0L)

    override fun acquire(requirement: ToolRequirement): ToolAcquisition {
        val token = sessionToken ?: return refused(ToolRefusal.Unavailable(UNREACHABLE))
        val idempotencyKey = UUID.randomUUID().toString()
        val acquisitionOrdinal = acquisitions.incrementAndGet()
        val line = ToolBrokerWire.encodeAcquire(token, idempotencyKey, acquisitionOrdinal, requirement)
        val answer = when (val exchange = exchangeUntilAnswered(line)) {
            is ExchangeOutcome.Answered -> exchange.line
            ExchangeOutcome.Unreachable -> return refused(ToolRefusal.Unavailable(UNREACHABLE))
            ExchangeOutcome.TimedOut -> return refused(ToolRefusal.Unavailable("provider-timeout"))
        }
        return when (val reading = ToolBrokerWire.decodeResponse(answer)) {
            ToolBrokerWire.ResponseReading.Unreadable ->
                refused(ToolRefusal.Unavailable(ANSWER_NOT_READABLE))

            is ToolBrokerWire.ResponseReading.Released ->
                refused(ToolRefusal.Unavailable(ANSWER_NOT_READABLE))

            is ToolBrokerWire.ResponseReading.Refused -> refused(refusalOf(requirement, reading))
            is ToolBrokerWire.ResponseReading.Granted -> granted(requirement, token, idempotencyKey, reading.materialization)
        }
    }

    /** What exchanging [line] with the broker came to. */
    private sealed interface ExchangeOutcome {

        /** The broker answered with [line]. */
        data class Answered(val line: String) : ExchangeOutcome

        /** The broker could not be reached even by the repetition. */
        data object Unreachable : ExchangeOutcome

        /** The broker stayed silent past the whole waiting budget of this ask. */
        data object TimedOut : ExchangeOutcome
    }

    /**
     * The answer line for [line], or the named negative that stopped the exchanges.
     *
     * The repetition sends the identical line: it carries the idempotency key that makes the
     * second ask the same ask, so a first ask whose answer was lost cannot acquire twice. A
     * transport failure is repeated once. A timed-out exchange is repeated while the waiting
     * budget lasts, because the broker may still be holding the ask for a provider that
     * renewed it; each timed-out exchange already waited its own window, so the repetition
     * cannot spin against a quiet broker.
     */
    private fun exchangeUntilAnswered(line: String): ExchangeOutcome {
        val startedNanos = System.nanoTime()
        var failures = 0
        while (true) {
            try {
                return ExchangeOutcome.Answered(link.exchange(line))
            } catch (failure: CredentialBrokerRefusedException) {
                if (failure.refusal == CredentialBrokerRefusal.BROKER_TIMED_OUT) {
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
                    if (elapsed >= maxWaitMillis) return ExchangeOutcome.TimedOut
                } else {
                    failures++
                    if (failures >= 2) return ExchangeOutcome.Unreachable
                }
            } catch (_: Throwable) {
                // What the link threw may have been made of what it read; nothing of it travels.
                failures++
                if (failures >= 2) return ExchangeOutcome.Unreachable
            }
        }
    }

    /**
     * The acquisition [materialization] earns for [requirement], after verifying it here.
     *
     * The broker already verified it against the same requirement; verifying again where it
     * is going to be activated is what keeps a descriptor nobody checked from reaching a
     * step: a broker is a carrier, not an authority.
     */
    private fun granted(
        requirement: ToolRequirement,
        token: String,
        idempotencyKey: String,
        materialization: ToolMaterialization,
    ): ToolAcquisition {
        materialization.verificationRefusal(requirement)?.let { return refused(it) }
        if (materialization.binDirectories.any { !Files.isDirectory(Path.of(it)) }) {
            return refused(
                ToolRefusal.InvalidDescriptor(requirement, "a directory of the materialization does not exist"),
            )
        }
        return ToolAcquisition.Acquired(SocketToolHandle(materialization, link, token, idempotencyKey))
    }

    /**
     * The refusal a refused answer earns, in the run's own types.
     *
     * The requirement the answer carries wins when it carries one, because it is the
     * requirement the refusal was decided for; a line that carries none is read against the
     * requirement this run asked with, as such lines were read before they carried one. A
     * case missing a fact its word promises —a line the wire reader would not hand over—
     * arrives as the provider not answering, named by its word, never as a case invented
     * to fill the gap.
     */
    private fun refusalOf(requirement: ToolRequirement, reading: ToolBrokerWire.ResponseReading.Refused): ToolRefusal {
        val asked = reading.requirement ?: requirement
        return when (reading.word) {
            "not-installed" -> ToolRefusal.NotInstalled(asked)
            "version-mismatch" ->
                ToolRefusal.VersionMismatch(asked, reading.installedVersion ?: requirement.version)

            "digest-mismatch" -> digestMismatchOf(asked, requirement, reading)
            "invalid-descriptor" -> ToolRefusal.InvalidDescriptor(
                asked,
                reading.detail ?: "the provider declared the installation invalid",
            )

            "unconfigured" -> ToolRefusal.Unconfigured
            "unavailable" -> ToolRefusal.Unavailable(reading.reason ?: "provider-denied")
            "duplicate-tool", "conflicting-exports", "reserved-export" -> compositionRefusalOf(reading)
            "incompatible-platform", "backend-not-allowed", "source-not-approved" ->
                approvalRefusalOf(asked, reading)

            "catalogue-invalid", "installer-unavailable", "installation-failed", "installation-timed-out",
            "installation-cancelled", "offline-unavailable", "content-mismatch", "not-relocatable",
            -> installationRefusalOf(asked, reading)

            ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE,
            ToolBrokerWire.REFUSAL_SESSION_NOT_RECOGNIZED,
            ToolBrokerWire.REFUSAL_BROKER_FAILED,
            -> ToolRefusal.Unavailable(reading.word)

            // Unreachable from the wire: a word of this contract is one of the cases above,
            // and any other word is unreadable there. Named by its word if it ever arrives.
            else -> ToolRefusal.Unavailable(reading.word)
        }
    }

    /** The refusal between tools of one scope, or the provider not answering by its word. */
    private fun compositionRefusalOf(reading: ToolBrokerWire.ResponseReading.Refused): ToolRefusal =
        when (reading.word) {
            "duplicate-tool" ->
                reading.name?.let { ToolRefusal.DuplicateTool(it) } ?: ToolRefusal.Unavailable(reading.word)

            "conflicting-exports" -> {
                val variable = reading.variable
                val firstTool = reading.firstTool
                val secondTool = reading.secondTool
                if (variable != null && firstTool != null && secondTool != null) {
                    ToolRefusal.ConflictingExports(variable, firstTool, secondTool)
                } else {
                    ToolRefusal.Unavailable(reading.word)
                }
            }

            "reserved-export" -> {
                val variable = reading.variable
                val tool = reading.tool
                if (variable != null && tool != null) {
                    ToolRefusal.ReservedExport(variable, tool)
                } else {
                    ToolRefusal.Unavailable(reading.word)
                }
            }

            else -> ToolRefusal.Unavailable(reading.word)
        }

    /** The refusal an unapproved origin earns, or the provider not answering by its word. */
    private fun approvalRefusalOf(
        asked: ToolRequirement,
        reading: ToolBrokerWire.ResponseReading.Refused,
    ): ToolRefusal = when (reading.word) {
        "backend-not-allowed" ->
            reading.backend?.let { ToolRefusal.BackendNotAllowed(asked, it) }
                ?: ToolRefusal.Unavailable(reading.word)

        "source-not-approved" ->
            reading.source?.let { ToolRefusal.SourceNotApproved(asked, it) }
                ?: ToolRefusal.Unavailable(reading.word)

        "incompatible-platform" -> {
            val required = reading.requiredPlatform
            val actual = reading.actualPlatform
            if (required != null && actual != null) {
                ToolRefusal.IncompatiblePlatform(asked, required, actual)
            } else {
                ToolRefusal.Unavailable(reading.word)
            }
        }

        else -> ToolRefusal.Unavailable(reading.word)
    }

    /** The refusal an installation earns, or the provider not answering by its word. */
    private fun installationRefusalOf(
        asked: ToolRequirement,
        reading: ToolBrokerWire.ResponseReading.Refused,
    ): ToolRefusal = when (reading.word) {
        "catalogue-invalid" ->
            reading.detail?.let { ToolRefusal.CatalogueInvalid(it) } ?: ToolRefusal.Unavailable(reading.word)

        "installer-unavailable" ->
            reading.detail?.let { ToolRefusal.InstallerUnavailable(it) }
                ?: ToolRefusal.Unavailable(reading.word)

        "installation-failed" ->
            reading.detail?.let { ToolRefusal.InstallationFailed(asked, it) }
                ?: ToolRefusal.Unavailable(reading.word)

        "installation-timed-out" ->
            reading.timeoutSeconds?.let { ToolRefusal.InstallationTimedOut(asked, it) }
                ?: ToolRefusal.Unavailable(reading.word)

        "installation-cancelled" -> ToolRefusal.InstallationCancelled(asked)
        "offline-unavailable" -> ToolRefusal.OfflineUnavailable(asked)
        "content-mismatch" -> contentMismatchOf(asked, reading)
        "not-relocatable" ->
            reading.detail?.let { ToolRefusal.NotRelocatable(asked, it) }
                ?: ToolRefusal.Unavailable(reading.word)

        else -> ToolRefusal.Unavailable(reading.word)
    }

    private fun digestMismatchOf(
        asked: ToolRequirement,
        requirement: ToolRequirement,
        reading: ToolBrokerWire.ResponseReading.Refused,
    ): ToolRefusal {
        val actual = digestOf(reading.actualDigest)
            ?: return ToolRefusal.InvalidDescriptor(asked, "the provider denial could not be read")
        val expected = digestOf(reading.expectedDigest) ?: requirement.digest ?: actual
        return ToolRefusal.DigestMismatch(asked, expected, actual)
    }

    private fun contentMismatchOf(
        asked: ToolRequirement,
        reading: ToolBrokerWire.ResponseReading.Refused,
    ): ToolRefusal {
        val expected = digestOf(reading.expectedDigest)
        val actual = digestOf(reading.actualDigest)
        return if (expected != null && actual != null) {
            ToolRefusal.ContentMismatch(asked, expected, actual)
        } else {
            ToolRefusal.Unavailable(reading.word)
        }
    }

    /** The digest [text] carries, or null when it carries none that a reader may hand on. */
    private fun digestOf(text: String?): Digest? =
        try {
            text?.let { Digest(it) }
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun refused(reason: ToolRefusal): ToolAcquisition = ToolAcquisition.Refused(reason)

    /**
     * A handle over one acquisition: closing it releases that acquisition exactly once.
     *
     * The release is best-effort by contract: the close of a handle must not fail the scope
     * that ended, so a broker that cannot be reached leaves the release to the end of the run.
     */
    private class SocketToolHandle(
        override val materialization: ToolMaterialization,
        private val link: CredentialBrokerLink,
        private val token: String,
        private val idempotencyKey: String,
    ) : ToolHandle {

        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                link.exchange(ToolBrokerWire.encodeRelease(token, idempotencyKey))
            } catch (_: Throwable) {
                // The scope ended either way; the run's end lets go of what is still held.
            }
        }
    }

    internal companion object {

        /** The word of a broker that could not be reached even by the repetition. */
        const val UNREACHABLE: String = "tool-broker-unreachable"

        /** The word of an answer that is not the broker's contract. */
        const val ANSWER_NOT_READABLE: String = "tool-broker-answer-not-readable"

        /**
         * The provider of the broker whose files are in [directory].
         *
         * The token is read once and its file is deleted whatever happens, by the same rule
         * the credential broker's token is read by: [SocketCredentialProvider.takeSessionToken]
         * is the one reader, and this provider asks it for the tool token of the lease.
         */
        /**
         * How long one exchange may take: longer than the ask deadline of the sessions, so
         * that a refusal decided there arrives as an answer and not as a timeout here.
         */
        const val DEFAULT_DEADLINE_MILLIS: Long = 30_000L

        fun inDirectory(
            directory: Path,
            deadlineMillis: Long = DEFAULT_DEADLINE_MILLIS,
        ): SocketToolProvider =
            SocketToolProvider(
                UnixSocketBrokerLink(directory.resolve(RunBrokerLease.TOOL_SOCKET_FILE_NAME), deadlineMillis),
                SocketCredentialProvider.takeSessionToken(directory.resolve(RunBrokerLease.TOOL_TOKEN_FILE_NAME)),
            )
    }
}
