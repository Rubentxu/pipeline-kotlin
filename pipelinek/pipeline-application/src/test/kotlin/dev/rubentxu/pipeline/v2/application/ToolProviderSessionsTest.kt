package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.service.ServiceToolDenial
import dev.rubentxu.pipeline.v2.service.ServiceToolDescriptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The tool provider sessions, against doubles.
 *
 * ## The guarantee under trial
 *
 * That an acquisition is answered once, by the session it asked, with a descriptor that
 * satisfies the requirement or with a named refusal — and that a repeated ask under the same
 * idempotency key returns the outcome already decided instead of handing the question to the
 * provider again, that a stale answer is refused as unknown, that a vanished provider leaves
 * the run refused instead of answered from elsewhere, and that a release reaches the session
 * the acquisition was asked of.
 *
 * ## Why this instrument
 *
 * The rules are about threads, deadlines and leases: a fake clock decides them without a
 * socket, and a thread per blocking ask makes the interleavings observable.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ToolProviderSessionsTest {

    @Volatile
    private var now: Long = 1_000_000L

    private val sessions = ToolProviderSessions(clock = { now })

    private fun requirement() = ToolRequirement("probe", "1", Digest("sha256:probe-1"))

    private fun descriptor(
        name: String = "probe",
        version: String = "1",
        digest: String = "sha256:probe-1",
    ) = ServiceToolDescriptor(
        name = name,
        version = version,
        digest = digest,
        root = "/opt/tools/probe/1",
        binDirectories = listOf("/opt/tools/probe/1/bin"),
        exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
    )

    private fun materialization() = ToolMaterialization(
        release = ToolRelease("probe", "1", Digest("sha256:probe-1")),
        root = "/opt/tools/probe/1",
        binDirectories = listOf("/opt/tools/probe/1/bin"),
        exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
    )

    private fun registered(owner: String = OWNER, provider: String = PROVIDER): ProviderRegistrationOutcome.Registered =
        assertInstanceOf(
            ProviderRegistrationOutcome.Registered::class.java,
            sessions.register(owner, provider),
        )

    /** Starts an acquisition that blocks until the session answers it. */
    private fun asking(
        owner: String = OWNER,
        provider: String = PROVIDER,
        execution: String = EXECUTION,
        attempt: Long = 1L,
        key: String = "key-1",
        requirement: ToolRequirement = requirement(),
    ): CompletableFuture<ToolResolution> = CompletableFuture.supplyAsync {
        sessions.acquire(owner, provider, execution, attempt, key, requirement)
    }

    private fun asked(sessionId: String, owner: String = OWNER): ToolPollOutcome.Acquire {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val outcome = sessions.poll(owner, sessionId, 0L)
            if (outcome is ToolPollOutcome.Acquire) return outcome
            Thread.sleep(5L)
        }
        error("the acquisition was never handed to a poll")
    }

    @Test
    fun `a grant hands the verified release over with its revision`() {
        val registered = registered()
        val future = asking()

        val asked = asked(registered.sessionId)
        assertEquals(EXECUTION, asked.correlationId)
        assertEquals(1L, asked.attempt)
        assertEquals("key-1", asked.idempotencyKey)
        assertEquals(requirement(), asked.requirement)

        val outcome = sessions.answer(OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(), null)

        assertInstanceOf(ProviderSessionOutcome.Accepted::class.java, outcome)
        val granted = assertInstanceOf(ToolResolution.Granted::class.java, future.get(10, TimeUnit.SECONDS))
        assertEquals("rev-7", granted.revision)
        assertEquals(materialization(), granted.materialization)
        assertEquals(1, sessions.heldAcquisitions())
    }

    @Test
    fun `a repeated ask under the same key returns the outcome already decided and asks nobody again`() {
        val registered = registered()
        val first = asking()
        val asked = asked(registered.sessionId)
        sessions.answer(OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(), null)
        first.get(10, TimeUnit.SECONDS)

        val repeated = sessions.acquire(OWNER, PROVIDER, EXECUTION, 1L, "key-1", requirement())

        assertInstanceOf(ToolResolution.Granted::class.java, repeated)
        assertEquals(
            ToolPollOutcome.Idle,
            sessions.poll(OWNER, registered.sessionId, 0L),
            "the repeated ask was not handed to the provider a second time",
        )
        assertEquals(1, sessions.heldAcquisitions(), "no second acquisition was taken")
    }

    @Test
    fun `a denial arrives as the refusal it names`() {
        val registered = registered()
        val future = asking(key = "key-denied")
        val asked = asked(registered.sessionId)

        val outcome = sessions.answer(
            OWNER, registered.sessionId, asked.requestId, false, null, null,
            ServiceToolDenial.VersionMismatch("2"),
        )

        assertInstanceOf(ProviderSessionOutcome.Accepted::class.java, outcome)
        val refused = assertInstanceOf(ToolResolution.Refused::class.java, future.get(10, TimeUnit.SECONDS))
        val mismatch = assertInstanceOf(ToolRefusal.VersionMismatch::class.java, refused.refusal)
        assertEquals("2", mismatch.installedVersion)
    }

    @Test
    fun `a request is answered once and the second answer is refused as unknown`() {
        val registered = registered()
        val future = asking(key = "key-once")
        val asked = asked(registered.sessionId)
        sessions.answer(
            OWNER, registered.sessionId, asked.requestId, false, null, null, ServiceToolDenial.NotInstalled,
        )
        future.get(10, TimeUnit.SECONDS)

        val second = sessions.answer(
            OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(), null,
        )

        val refused = assertInstanceOf(ProviderSessionOutcome.Refused::class.java, second)
        assertEquals("request-unknown", refused.reason)
    }

    @Test
    fun `a grant of another version is refused to the provider and fails the ask with that refusal`() {
        val registered = registered()
        val future = asking(key = "key-version")
        val asked = asked(registered.sessionId)

        val outcome = sessions.answer(
            OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(version = "2"), null,
        )

        val refused = assertInstanceOf(ProviderSessionOutcome.Refused::class.java, outcome)
        assertEquals("answer-version-mismatch", refused.reason)
        val resolution = assertInstanceOf(ToolResolution.Refused::class.java, future.get(10, TimeUnit.SECONDS))
        assertInstanceOf(ToolRefusal.VersionMismatch::class.java, resolution.refusal)
    }

    @Test
    fun `a grant of another digest than the pinned one is refused to the provider and fails the ask`() {
        val registered = registered()
        val future = asking(key = "key-digest")
        val asked = asked(registered.sessionId)

        val outcome = sessions.answer(
            OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(digest = "sha256:other"), null,
        )

        val refused = assertInstanceOf(ProviderSessionOutcome.Refused::class.java, outcome)
        assertEquals("answer-digest-mismatch", refused.reason)
        val resolution = assertInstanceOf(ToolResolution.Refused::class.java, future.get(10, TimeUnit.SECONDS))
        assertInstanceOf(ToolRefusal.DigestMismatch::class.java, resolution.refusal)
    }

    @Test
    fun `an ask nobody answers times out and a late answer is refused as unknown`() {
        // A lease longer than the ask deadline, as a polling controller keeps it: the ask
        // times out while its session is still alive to be answered late.
        val local = ToolProviderSessions(
            clock = { now },
            limits = ToolProviderLimits(leaseMillis = 60_000L, askDeadlineMillis = 5_000L),
        )
        val registered = assertInstanceOf(
            ProviderRegistrationOutcome.Registered::class.java,
            local.register(OWNER, PROVIDER),
        )
        val future = java.util.concurrent.CompletableFuture.supplyAsync {
            local.acquire(OWNER, PROVIDER, EXECUTION, 1L, "key-late", requirement())
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var asked: ToolPollOutcome.Acquire? = null
        while (asked == null && System.nanoTime() < deadline) {
            val outcome = local.poll(OWNER, registered.sessionId, 0L)
            if (outcome is ToolPollOutcome.Acquire) asked = outcome else Thread.sleep(5L)
        }
        val askedRequest = checkNotNull(asked).requestId

        now += 5_001L

        val resolution = assertInstanceOf(ToolResolution.Refused::class.java, future.get(10, TimeUnit.SECONDS))
        assertEquals(
            ToolRefusal.Unavailable("provider-timeout"),
            resolution.refusal,
            "the run is told the provider did not answer, by name",
        )
        val late = local.answer(OWNER, registered.sessionId, askedRequest, true, "rev-7", descriptor(), null)
        assertEquals(
            "request-unknown",
            assertInstanceOf(ProviderSessionOutcome.Refused::class.java, late).reason,
            "an answer after the deadline decides nothing",
        )
    }

    @Test
    fun `closing the session fails the waiting ask as provider gone`() {
        val registered = registered()
        val future = asking(key = "key-gone")
        asked(registered.sessionId)

        sessions.close(OWNER, registered.sessionId)

        val resolution = assertInstanceOf(ToolResolution.Refused::class.java, future.get(10, TimeUnit.SECONDS))
        assertEquals(ToolRefusal.Unavailable("provider-gone"), resolution.refusal)
    }

    @Test
    fun `a session that lapses fails the waiting ask and a later registration does not inherit it`() {
        val registered = registered()
        val future = asking(key = "key-lapsed")
        asked(registered.sessionId)

        now += ToolProviderLimits().leaseMillis + ToolProviderLimits().askDeadlineMillis + 1L

        val resolution = assertInstanceOf(ToolResolution.Refused::class.java, future.get(10, TimeUnit.SECONDS))
        assertTrue(resolution.refusal is ToolRefusal.Unavailable, "a lapsed session is a named unavailability")
        assertEquals(
            ToolPollOutcome.Refused("provider-session-unknown", "no such session for this credential"),
            sessions.poll(OWNER, registered.sessionId, 0L),
        )
        val again = registered()
        assertEquals(
            ToolPollOutcome.Idle,
            sessions.poll(OWNER, again.sessionId, 0L),
            "the ask of the lapsed session was not handed to the new one",
        )
    }

    @Test
    fun `another credential can neither poll nor answer nor be asked`() {
        val registered = registered()
        val future = asking(key = "key-owner")
        val asked = asked(registered.sessionId)

        assertEquals(
            ToolPollOutcome.Refused("provider-session-unknown", "no such session for this credential"),
            sessions.poll(OTHER, registered.sessionId, 0L),
        )
        val stolen = sessions.answer(OTHER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(), null)
        assertInstanceOf(ProviderSessionOutcome.Refused::class.java, stolen)
        assertEquals(
            ToolResolution.Refused(ToolRefusal.Unavailable("provider-not-registered")),
            sessions.acquire(OTHER, PROVIDER, EXECUTION, 1L, "key-other", requirement()),
        )

        sessions.answer(OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(), null)
        assertInstanceOf(ToolResolution.Granted::class.java, future.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun `a release reaches the session the acquisition was asked of`() {
        val registered = registered()
        val future = asking(key = "key-release")
        val asked = asked(registered.sessionId)
        sessions.answer(OWNER, registered.sessionId, asked.requestId, true, "rev-7", descriptor(), null)
        future.get(10, TimeUnit.SECONDS)

        val released = sessions.releaseAcquisition(OWNER, PROVIDER, EXECUTION, "key-release")

        assertInstanceOf(ProviderSessionOutcome.Accepted::class.java, released)
        assertEquals(0, sessions.heldAcquisitions())
        assertEquals(
            ToolPollOutcome.Released("key-release", EXECUTION, "probe", "1"),
            sessions.poll(OWNER, registered.sessionId, 0L),
        )
        assertEquals(
            ToolPollOutcome.Idle,
            sessions.poll(OWNER, registered.sessionId, 0L),
            "the release is delivered once",
        )
    }

    @Test
    fun `the end of a run fails its waiting asks and releases what it held`() {
        val registered = registered()
        val held = asking(key = "key-held")
        val heldAsked = asked(registered.sessionId)
        sessions.answer(OWNER, registered.sessionId, heldAsked.requestId, true, "rev-7", descriptor(), null)
        held.get(10, TimeUnit.SECONDS)
        val waiting = asking(attempt = 2L, key = "key-waiting")
        asked(registered.sessionId)

        sessions.releaseRun(OWNER, EXECUTION)

        val resolution = assertInstanceOf(ToolResolution.Refused::class.java, waiting.get(10, TimeUnit.SECONDS))
        assertEquals(ToolRefusal.Unavailable("run-ended"), resolution.refusal)
        assertEquals(0, sessions.heldAcquisitions())
        assertEquals(
            ToolPollOutcome.Released("key-held", EXECUTION, "probe", "1"),
            sessions.poll(OWNER, registered.sessionId, 0L),
            "the controller is told what the ended run still held",
        )
    }

    @Test
    fun `a name that is not legal and a name already held are refused and another credential has its own namespace`() {
        assertEquals(
            ProviderRegistrationOutcome.Refused(
                "provider-name-not-legal",
                "a provider name matches [A-Za-z][A-Za-z0-9_-]{0,63}",
            ),
            sessions.register(OWNER, "9tools"),
        )
        registered()
        assertEquals(
            "provider-name-taken",
            assertInstanceOf(
                ProviderRegistrationOutcome.Refused::class.java,
                sessions.register(OWNER, PROVIDER),
            ).reason,
        )
        assertInstanceOf(
            ProviderRegistrationOutcome.Registered::class.java,
            sessions.register(OTHER, PROVIDER),
        )
    }

    @Test
    fun `a session has one poll at a time`() {
        val registered = registered()
        val first = CompletableFuture.supplyAsync { sessions.poll(OWNER, registered.sessionId, 5_000L) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (sessions.waitingPolls() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
        assertEquals(1, sessions.waitingPolls())

        val second = sessions.poll(OWNER, registered.sessionId, 0L)

        assertEquals(
            ToolPollOutcome.Refused(
                "poll-already-waiting",
                "a poll of this session is already waiting; a session has one poll at a time",
            ),
            second,
        )
        now += ToolProviderLimits().maxPollMillis + 1L
        assertEquals(ToolPollOutcome.Idle, first.get(10, TimeUnit.SECONDS))
    }

    private companion object {
        const val OWNER: String = "owner-one"
        const val OTHER: String = "owner-two"
        const val PROVIDER: String = "tools"
        const val EXECUTION: String = "corr-1"
    }
}
