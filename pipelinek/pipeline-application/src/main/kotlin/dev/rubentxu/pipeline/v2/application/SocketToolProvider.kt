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
 * exchange is retried once on a transport failure, with the identical line: the key is what
 * makes the repetition safe.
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
 */
internal class SocketToolProvider(
    private val link: CredentialBrokerLink,
    private val sessionToken: String?,
) : ToolProvider {

    /** How many acquisitions this run has asked for: the ordinal the next ask carries. */
    private val acquisitions = AtomicLong(0L)

    override fun acquire(requirement: ToolRequirement): ToolAcquisition {
        val token = sessionToken ?: return refused(ToolRefusal.Unavailable(UNREACHABLE))
        val idempotencyKey = UUID.randomUUID().toString()
        val attempt = acquisitions.incrementAndGet()
        val line = ToolBrokerWire.encodeAcquire(token, idempotencyKey, attempt, requirement)
        val answer = exchangeTwice(line) ?: return refused(ToolRefusal.Unavailable(UNREACHABLE))
        return when (val reading = ToolBrokerWire.decodeResponse(answer)) {
            ToolBrokerWire.ResponseReading.Unreadable ->
                refused(ToolRefusal.Unavailable(ANSWER_NOT_READABLE))

            is ToolBrokerWire.ResponseReading.Released ->
                refused(ToolRefusal.Unavailable(ANSWER_NOT_READABLE))

            is ToolBrokerWire.ResponseReading.Refused -> refused(refusalOf(requirement, reading))
            is ToolBrokerWire.ResponseReading.Granted -> granted(requirement, token, idempotencyKey, reading.materialization)
        }
    }

    /**
     * The answer line for [line], or null when the broker could not be reached twice.
     *
     * The repetition sends the identical line: it carries the idempotency key that makes the
     * second ask the same ask, so a first ask whose answer was lost cannot acquire twice.
     */
    private fun exchangeTwice(line: String): String? {
        try {
            return link.exchange(line)
        } catch (_: Throwable) {
            // What the link threw may have been made of what it read; nothing of it travels.
        }
        return try {
            link.exchange(line)
        } catch (_: Throwable) {
            null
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

    /** The refusal a refused answer earns, in the run's own types. */
    private fun refusalOf(requirement: ToolRequirement, reading: ToolBrokerWire.ResponseReading.Refused): ToolRefusal =
        when (reading.word) {
            "not-installed" -> ToolRefusal.NotInstalled(requirement)
            "version-mismatch" -> ToolRefusal.VersionMismatch(requirement, reading.installedVersion ?: requirement.version)
            "digest-mismatch" -> digestMismatchOf(requirement, reading.actualDigest)
            "invalid-descriptor" ->
                ToolRefusal.InvalidDescriptor(requirement, "the provider declared the installation invalid")

            "unconfigured" -> ToolRefusal.Unconfigured
            "unavailable" -> ToolRefusal.Unavailable(reading.reason ?: "provider-denied")
            else -> ToolRefusal.Unavailable(reading.word)
        }

    private fun digestMismatchOf(requirement: ToolRequirement, actualDigest: String?): ToolRefusal {
        val actual = try {
            actualDigest?.let { Digest(it) }
        } catch (_: IllegalArgumentException) {
            null
        } ?: return ToolRefusal.InvalidDescriptor(requirement, "the provider denial could not be read")
        return ToolRefusal.DigestMismatch(requirement, requirement.digest ?: actual, actual)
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
