package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.domain.tool.verificationRefusal
import dev.rubentxu.pipeline.v2.service.ServiceToolDenial
import dev.rubentxu.pipeline.v2.service.ServiceToolDescriptor
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What a poll of a tool provider session came to. */
internal sealed interface ToolPollOutcome {
    /**
     * A run asks for the tool [requirement]; the provider answers with [requestId].
     *
     * It names the run ([correlationId]) and the ordinal of this acquisition within that run
     * ([acquisitionOrdinal]) so the controller can show its operator which execution is asking,
     * and it carries the [idempotencyKey] the run repeats when it asks again after a lost answer.
     * The ordinal counts acquisitions, not executions: a run that acquires twice carries 1 and
     * then 2 under the same correlation.
     *
     * [budgetMillis] is the time left of the current slice before the ask expires, and
     * [totalBudgetMillis] the time left until the ask can no longer be renewed. Both are
     * relative to the moment of this poll, so no clock has to agree with this service's.
     */
    data class Acquire(
        val requestId: String,
        val correlationId: String,
        val acquisitionOrdinal: Long,
        val idempotencyKey: String,
        val requirement: ToolRequirement,
        val budgetMillis: Long,
        val totalBudgetMillis: Long,
    ) : ToolPollOutcome

    /** A run released the acquisition [idempotencyKey] of the tool [name] version [version]. */
    data class Released(
        val idempotencyKey: String,
        val correlationId: String,
        val name: String,
        val version: String,
    ) : ToolPollOutcome

    /** Nothing was asked or released within the wait. */
    data object Idle : ToolPollOutcome

    /** The poll was refused: the session is not one this owner holds. */
    data class Refused(val reason: String, val detail: String) : ToolPollOutcome
}

/** What renewing the budget of a tool acquisition came to. */
internal sealed interface ToolRenewOutcome {

    /** The ask lives on: [budgetMillis] remain of the slice, [totalBudgetMillis] of the whole ask. */
    data class Renewed(val budgetMillis: Long, val totalBudgetMillis: Long) : ToolRenewOutcome

    /** The ask was not renewed, for the named reason: it is unknown, spent or already expired. */
    data class Refused(val reason: String, val detail: String) : ToolRenewOutcome
}

/** What asking a connected provider for a tool release came to. */
internal sealed interface ToolResolution {
    /**
     * The provider handed the release over.
     *
     * [revision] is the revision of the definition the descriptor was read from, and
     * [materialization] is the verified descriptor: where the release is on this machine.
     */
    data class Granted(val revision: String, val materialization: ToolMaterialization) : ToolResolution

    /** The release was not handed over, for the named reason; nothing was invented and nobody else was asked. */
    data class Refused(val refusal: ToolRefusal) : ToolResolution
}

/** The door a run opens to ask a connected provider for one tool release. */
internal interface ToolAsker {
    /**
     * Asks the provider [provider] that [owner] registered for a release satisfying
     * [requirement], on behalf of the run [execution] at acquisition ordinal [acquisitionOrdinal].
     *
     * [idempotencyKey] makes a repeated ask the same ask: it returns the outcome the first ask
     * already decided, without handing the question to the provider a second time.
     *
     * [runDeadlineAtMillis] bounds every renewal of this ask when the caller knows the deadline
     * of the run; null leaves the bound to the limits of the sessions alone.
     *
     * Blocks the caller until the provider answers, the session is gone or the deadline of the
     * limits passes. It never throws and it never falls back to another provider.
     */
    fun acquire(
        owner: String,
        provider: String,
        execution: String,
        acquisitionOrdinal: Long,
        idempotencyKey: String,
        requirement: ToolRequirement,
        runDeadlineAtMillis: Long? = null,
    ): ToolResolution

    /** Releases the acquisition [idempotencyKey] of the run [execution] under [provider]. */
    fun releaseAcquisition(
        owner: String,
        provider: String,
        execution: String,
        idempotencyKey: String,
    ): ProviderSessionOutcome

    /** Fails every ask of the run [execution] that [owner] started, because the run is over. */
    fun releaseRun(owner: String, execution: String)
}

/**
 * The bounds of the tool provider sessions.
 *
 * The lease must outlast the longest poll, as it does for the other provider sessions. The ask
 * deadline is longer than a credential's because a controller may have to resolve a definition
 * before it answers, and shorter than any deadline a run sets for itself: the run must hear the
 * refusal from here before it gives up waiting.
 *
 * An ask deadline is one slice, not the life of an ask: a provider that is still working renews
 * the slice instead of racing it. `maxAskMillis` bounds the whole life of one ask across every
 * renewal, and the deadline of the run bounds it tighter when the caller knows it. Fifteen
 * minutes leaves room for an installation that takes minutes while a provider that went quiet
 * mid-installation still stops being waited on.
 *
 * `maxSessions` is 4 for the same reason the other providers keep 4: every session may keep one
 * poll waiting and a waiting poll holds a thread of the pool that answers every other question.
 */
internal data class ToolProviderLimits(
    val leaseMillis: Long = 15_000L,
    val maxPollMillis: Long = 5_000L,
    val askDeadlineMillis: Long = 20_000L,
    val maxSessions: Int = 4,
    val maxPendingPerSession: Int = 4,
    val maxAcquisitionsPerSession: Int = 16,
    val maxAskMillis: Long = 900_000L,
) {
    init {
        require(maxPollMillis > 0L) { "the longest poll must be positive" }
        require(leaseMillis > maxPollMillis) { "the lease must outlast the longest poll" }
        require(askDeadlineMillis > 0L) { "the ask deadline must be positive" }
        require(maxSessions > 0) { "at least one session must be allowed" }
        require(maxPendingPerSession > 0) { "at least one pending ask must be allowed per session" }
        require(maxAcquisitionsPerSession > 0) { "at least one held acquisition must be allowed" }
        require(maxAskMillis >= askDeadlineMillis) { "the longest ask must hold at least one slice" }
    }
}

/**
 * The tool provider sessions of the service: how a controller connected to it hands a run the
 * descriptor of the release a `withTools` scope asked for, while the release stays where the
 * controller put it on this machine.
 *
 * ## Why it is a poll and not a held connection
 *
 * The wire carries one request per connection, so a provider holds none. It registers a session,
 * polls it for acquisitions and releases, and answers each acquisition with a separate call. The
 * session is a lease the provider renews by being seen; a provider that vanishes lapses and its
 * pending asks fail.
 *
 * ## The rules that make it safe
 *
 *  - A session belongs to the credential that registered it, and so does its name: another
 *    credential has a name space of its own and can neither answer nor be asked.
 *  - An ask is queued on the ONE session it asked, bound to the run that asked and to the
 *    attempt that ran it. If that session closes or lapses the ask fails as gone; a later
 *    session of the same name is never handed the request.
 *  - An ask is identified by its idempotency key. A repeated ask with the same key returns the
 *    outcome the first ask decided —granted or refused— without handing the question to the
 *    provider a second time, so a lost answer cannot become a second acquisition. The outcome
 *    is forgotten when the acquisition is released.
 *  - A request is answered once, by the session it was handed to. A grant whose descriptor does
 *    not satisfy the requirement it answered —another tool, another version, another digest,
 *    a directory outside its root— is refused to the provider AND fails the ask with that
 *    refusal: a provider gets no second try with a different descriptor.
 *  - A denial travels in the closed words of [ServiceToolDenial]: no detail of the backend
 *    that was asked reaches the run.
 *  - A release is queued to the session the acquisition was asked of, and an ask of a run that
 *    ended fails instead of waiting for a controller nobody is watching. A stale answer —
 *    after the deadline, after the release, from another session— is refused as unknown.
 *  - An ask that expires unrenewed fails its run as `provider-timeout`, and remembering its
 *    request id for a while lets a late answer or renewal be refused as `request-expired`
 *    instead of the same word an id that never existed earns.
 *  - A provider that is still working renews the slice of its ask. A renewal never grants more
 *    than one slice and never passes the bound of the whole ask, which the deadline of the run
 *    may tighten; the poll that hands the ask over and every renewal answer with the relative
 *    budget that remains, so the provider decides with the same numbers the service enforces.
 *
 * Time comes from the injected [clock]; waiting threads wake in short slices and compare it.
 */
internal class ToolProviderSessions(
    private val clock: () -> Long = System::currentTimeMillis,
    private val limits: ToolProviderLimits = ToolProviderLimits(),
) : ToolAsker {

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val sessionsById = LinkedHashMap<String, Session>()
    private val pendingById = LinkedHashMap<String, Pending>()
    private var polling = 0

    private sealed interface QueueItem {
        data class AcquireItem(val pending: Pending) : QueueItem

        data class ReleaseItem(
            val idempotencyKey: String,
            val execution: String,
            val name: String,
            val version: String,
        ) : QueueItem
    }

    private class Session(val id: String, val owner: String, val name: String, var lastSeen: Long) {
        val queued = ArrayDeque<QueueItem>()
        val pendingByKey = LinkedHashMap<String, Pending>()
        val completedByKey = LinkedHashMap<String, Completed>()

        /** Request ids that expired unrenewed, oldest first, so a late answer is told apart. */
        val expiredRequestIds = LinkedHashSet<String>()

        /** Whether a poll of this session is inside its wait. */
        var polling = false

        /** Remembers [requestId] as expired, forgetting the oldest memory past the bound. */
        fun noteExpired(requestId: String) {
            expiredRequestIds.add(requestId)
            while (expiredRequestIds.size > MAX_EXPIRED_REMEMBERED) {
                expiredRequestIds.remove(expiredRequestIds.first())
            }
        }
    }

    private class Pending(
        val id: String,
        val session: Session,
        val execution: String,
        val acquisitionOrdinal: Long,
        val idempotencyKey: String,
        val requirement: ToolRequirement,
        /** The moment the current slice ends; a renewal moves it, never past [overallDeadlineMillis]. */
        var deadline: Long,
        val overallDeadlineMillis: Long,
    ) {
        var asked = false
        var outcome: ToolResolution? = null
    }

    private class Completed(
        val execution: String,
        val requirement: ToolRequirement,
        val resolution: ToolResolution,
    )

    /** Registers a session of [provider] for [owner]. */
    fun register(owner: String, provider: String): ProviderRegistrationOutcome {
        if (!isLegalProviderName(provider)) {
            return ProviderRegistrationOutcome.Refused(
                "provider-name-not-legal",
                "a provider name matches $PROVIDER_NAME_SHAPE",
            )
        }
        lock.withLock {
            sweep()
            if (liveSession(owner, provider) != null) {
                return ProviderRegistrationOutcome.Refused(
                    "provider-name-taken",
                    "a live session of the provider '$provider' already exists for this credential",
                )
            }
            if (sessionsById.size >= limits.maxSessions) {
                return ProviderRegistrationOutcome.Refused(
                    "too-many-provider-sessions",
                    "the service keeps at most ${limits.maxSessions} tool provider sessions",
                )
            }
            val session = Session(UUID.randomUUID().toString(), owner, provider, clock())
            sessionsById[session.id] = session
            return ProviderRegistrationOutcome.Registered(session.id, limits.leaseMillis)
        }
    }

    /**
     * Waits up to [waitMillis], capped by the limits, for an acquisition or a release to reach
     * this session. Being inside a poll renews the lease.
     *
     * A session has at most ONE poll inside its wait: a second one is refused at once and the
     * first goes on waiting, so the polls cannot occupy the pool that answers every other question.
     */
    fun poll(owner: String, sessionId: String, waitMillis: Long): ToolPollOutcome {
        val wait = waitMillis.coerceIn(0L, limits.maxPollMillis)
        lock.withLock {
            sweep()
            val session = ownedSession(owner, sessionId) ?: return unknownSessionForPoll()
            if (session.polling) {
                return ToolPollOutcome.Refused(
                    "poll-already-waiting",
                    "a poll of this session is already waiting; a session has one poll at a time",
                )
            }
            val start = clock()
            session.polling = true
            polling++
            try {
                while (true) {
                    if (sessionsById[session.id] !== session) return unknownSessionForPoll()
                    session.lastSeen = clock()
                    when (val next = session.queued.removeFirstOrNull()) {
                        is QueueItem.AcquireItem -> {
                            next.pending.asked = true
                            val at = clock()
                            return ToolPollOutcome.Acquire(
                                next.pending.id,
                                next.pending.execution,
                                next.pending.acquisitionOrdinal,
                                next.pending.idempotencyKey,
                                next.pending.requirement,
                                (next.pending.deadline - at).coerceAtLeast(0L),
                                (next.pending.overallDeadlineMillis - at).coerceAtLeast(0L),
                            )
                        }

                        is QueueItem.ReleaseItem -> return ToolPollOutcome.Released(
                            next.idempotencyKey,
                            next.execution,
                            next.name,
                            next.version,
                        )

                        null -> Unit
                    }
                    if (clock() - start >= wait || !awaitChange()) return ToolPollOutcome.Idle
                }
            } finally {
                session.polling = false
                polling--
            }
        }
    }

    /**
     * Answers the request [requestId]: [granted] with the [revision] and [descriptor] of the
     * release, or not granted with the [denial].
     *
     * An answer that breaks a rule is refused to the provider AND fails the ask with the same
     * refusal the descriptor earned: a provider gets no second try.
     */
    fun answer(
        owner: String,
        sessionId: String,
        requestId: String,
        granted: Boolean,
        revision: String?,
        descriptor: ServiceToolDescriptor?,
        denial: ServiceToolDenial?,
    ): ProviderSessionOutcome {
        lock.withLock {
            sweep()
            val session = ownedSession(owner, sessionId) ?: return unknownSessionForAnswer()
            session.lastSeen = clock()
            val pending = pendingById[requestId]
            if (pending == null || pending.session !== session || !pending.asked) {
                return if (pending == null && requestId in session.expiredRequestIds) {
                    // An expired ask is told apart from one that never existed: the provider
                    // installed in good faith and must hear that its answer arrived too late.
                    ProviderSessionOutcome.Refused(
                        "request-expired",
                        "the request expired before it was answered; a new ask is needed",
                    )
                } else {
                    ProviderSessionOutcome.Refused("request-unknown", "no request of this session waits for that answer")
                }
            }
            if (!granted) {
                val refusal = denialRefusal(pending.requirement, denial)
                complete(pending, ToolResolution.Refused(refusal))
                return ProviderSessionOutcome.Accepted
            }
            return when (val judged = grantJudgement(pending.requirement, revision, descriptor)) {
                is GrantJudgement.Accepted -> {
                    complete(pending, ToolResolution.Granted(checkNotNull(revision), judged.materialization))
                    ProviderSessionOutcome.Accepted
                }

                is GrantJudgement.Breached -> {
                    complete(pending, ToolResolution.Refused(judged.refusal))
                    ProviderSessionOutcome.Refused(judged.reason, judged.detail)
                }
            }
        }
    }

    /**
     * Renews the budget of the request [requestId] by up to [extendMillis], capped to one slice.
     *
     * A renewal is granted only to a request this session was handed and has not answered, and
     * it never moves the deadline past the bound of the whole ask: the tighter of the run
     * deadline the ask was opened with and the longest ask of the limits. At that bound a
     * renewal is refused as spent instead of granting time that does not exist.
     */
    fun renew(owner: String, sessionId: String, requestId: String, extendMillis: Long): ToolRenewOutcome {
        lock.withLock {
            sweep()
            val session = ownedSession(owner, sessionId)
                ?: return ToolRenewOutcome.Refused(
                    "provider-session-unknown",
                    "no such session for this credential",
                )
            session.lastSeen = clock()
            val pending = pendingById[requestId]
            if (pending == null || pending.session !== session || !pending.asked) {
                return if (pending == null && requestId in session.expiredRequestIds) {
                    ToolRenewOutcome.Refused(
                        "request-expired",
                        "the request already expired; it cannot be renewed",
                    )
                } else {
                    ToolRenewOutcome.Refused("request-unknown", "no request of this session waits for a renewal")
                }
            }
            val slice = if (extendMillis > 0L) {
                minOf(extendMillis, limits.askDeadlineMillis)
            } else {
                limits.askDeadlineMillis
            }
            val now = clock()
            val renewedUntil = minOf(now + slice, pending.overallDeadlineMillis)
            if (renewedUntil <= pending.deadline) {
                return ToolRenewOutcome.Refused(
                    "acquire-budget-exhausted",
                    "the time available for this acquisition is spent",
                )
            }
            pending.deadline = renewedUntil
            return ToolRenewOutcome.Renewed(
                renewedUntil - now,
                pending.overallDeadlineMillis - now,
            )
        }
    }

    /** Closes the session; every ask waiting on it fails as gone. */
    fun close(owner: String, sessionId: String): ProviderSessionOutcome {
        lock.withLock {
            sweep()
            val session = ownedSession(owner, sessionId)
                ?: return ProviderSessionOutcome.Refused("provider-session-unknown", "no such session for this credential")
            drop(session)
            return ProviderSessionOutcome.Accepted
        }
    }

    override fun acquire(
        owner: String,
        provider: String,
        execution: String,
        acquisitionOrdinal: Long,
        idempotencyKey: String,
        requirement: ToolRequirement,
        runDeadlineAtMillis: Long?,
    ): ToolResolution {
        lock.withLock {
            sweep()
            val session = liveSession(owner, provider)
                ?: return ToolResolution.Refused(ToolRefusal.Unavailable("provider-not-registered"))
            session.completedByKey[idempotencyKey]?.let { completed ->
                return if (completed.execution == execution && completed.requirement == requirement) {
                    completed.resolution
                } else {
                    ToolResolution.Refused(ToolRefusal.Unavailable("ask-key-conflict"))
                }
            }
            session.pendingByKey[idempotencyKey]?.let { pending ->
                if (pending.execution != execution || pending.requirement != requirement) {
                    return ToolResolution.Refused(ToolRefusal.Unavailable("ask-key-conflict"))
                }
                return await(pending)
            }
            val held = session.completedByKey.values.count { it.resolution is ToolResolution.Granted }
            if (pendingById.values.count { it.session === session } >= limits.maxPendingPerSession ||
                held + session.pendingByKey.size >= limits.maxAcquisitionsPerSession
            ) {
                return ToolResolution.Refused(ToolRefusal.Unavailable("provider-busy"))
            }
            val now = clock()
            // The bound of the whole ask is the tighter of the run deadline and the longest ask.
            val overallDeadline = minOf(runDeadlineAtMillis ?: Long.MAX_VALUE, now + limits.maxAskMillis)
            if (overallDeadline <= now) {
                return ToolResolution.Refused(ToolRefusal.Unavailable("acquire-budget-exhausted"))
            }
            val pending = Pending(
                UUID.randomUUID().toString(),
                session,
                execution,
                acquisitionOrdinal,
                idempotencyKey,
                requirement,
                minOf(now + limits.askDeadlineMillis, overallDeadline),
                overallDeadline,
            )
            pendingById[pending.id] = pending
            session.pendingByKey[idempotencyKey] = pending
            session.queued.addLast(QueueItem.AcquireItem(pending))
            changed.signalAll()
            return await(pending)
        }
    }

    override fun releaseAcquisition(
        owner: String,
        provider: String,
        execution: String,
        idempotencyKey: String,
    ): ProviderSessionOutcome {
        lock.withLock {
            sweep()
            val session = liveSession(owner, provider)
                ?: return ProviderSessionOutcome.Refused("provider-session-unknown", "no such session for this credential")
            val completed = session.completedByKey[idempotencyKey]
            if (completed == null || completed.execution != execution) {
                return ProviderSessionOutcome.Refused("acquisition-unknown", "no held acquisition waits for that release")
            }
            session.completedByKey.remove(idempotencyKey)
            if (completed.resolution is ToolResolution.Granted) {
                session.queued.addLast(
                    QueueItem.ReleaseItem(
                        idempotencyKey,
                        execution,
                        completed.requirement.name,
                        completed.requirement.version,
                    ),
                )
                changed.signalAll()
            }
            return ProviderSessionOutcome.Accepted
        }
    }

    override fun releaseRun(owner: String, execution: String) {
        lock.withLock {
            for (session in sessionsById.values.filter { it.owner == owner }) {
                for (pending in pendingById.values.filter { it.session === session && it.execution == execution }) {
                    complete(pending, ToolResolution.Refused(ToolRefusal.Unavailable("run-ended")))
                }
                val held = session.completedByKey.entries.filter { it.value.execution == execution }
                for ((key, completed) in held) {
                    session.completedByKey.remove(key)
                    if (completed.resolution is ToolResolution.Granted) {
                        session.queued.addLast(
                            QueueItem.ReleaseItem(
                                key,
                                execution,
                                completed.requirement.name,
                                completed.requirement.version,
                            ),
                        )
                    }
                }
            }
            changed.signalAll()
        }
    }

    /** Whether [owner] holds a live session of [provider]. */
    fun hasSession(owner: String, provider: String): Boolean = lock.withLock {
        sweep()
        liveSession(owner, provider) != null
    }

    /** How many sessions are alive right now. */
    internal fun liveSessions(): Int = lock.withLock {
        sweep()
        sessionsById.size
    }

    /** How many asks wait for an answer right now. */
    internal fun pendingAsks(): Int = lock.withLock { pendingById.size }

    /** How many acquisitions are held right now, across every session. */
    internal fun heldAcquisitions(): Int = lock.withLock {
        sessionsById.values.sumOf { session -> session.completedByKey.values.count { it.resolution is ToolResolution.Granted } }
    }

    /** How many polls are inside their wait right now. */
    internal fun waitingPolls(): Int = lock.withLock { polling }

    /**
     * Waits until at least [count] asks wait for an answer, on the condition the asks
     * signal when they register. False when the bound of slices runs out first, so a
     * wait on a state that never arrives fails instead of hanging.
     */
    internal fun awaitPendingAsks(count: Int): Boolean = awaitCount { pendingById.size >= count }

    /**
     * Waits until at least [count] polls are inside their wait. False when the bound
     * of slices runs out first.
     */
    internal fun awaitWaitingPolls(count: Int): Boolean = awaitCount { polling >= count }

    /** Waits in slices for [reached], judging it under the lock, up to the slice bound. */
    private fun awaitCount(reached: () -> Boolean): Boolean {
        lock.withLock {
            var waits = 0
            while (!reached() && waits < MAX_AWAIT_SLICES) {
                if (!awaitChange()) break
                waits++
            }
            return reached()
        }
    }

    // ------------------------------------------------------------------ waiting

    private fun await(pending: Pending): ToolResolution {
        while (pending.outcome == null) {
            sweep()
            if (pending.outcome != null) break
            if (!awaitChange()) {
                complete(pending, ToolResolution.Refused(ToolRefusal.Unavailable("ask-interrupted")))
            }
        }
        return checkNotNull(pending.outcome)
    }

    /** Waits one slice for a change; false when the thread was interrupted. */
    private fun awaitChange(): Boolean = try {
        changed.await(SLICE_MILLIS, TimeUnit.MILLISECONDS)
        true
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    // ------------------------------------------------------------------ state

    private fun liveSession(owner: String, provider: String): Session? =
        sessionsById.values.firstOrNull { it.owner == owner && it.name == provider }

    private fun ownedSession(owner: String, sessionId: String): Session? =
        sessionsById[sessionId]?.takeIf { it.owner == owner }

    private fun complete(pending: Pending, outcome: ToolResolution, expired: Boolean = false) {
        if (pending.outcome != null) return
        if (expired) pending.session.noteExpired(pending.id)
        pending.outcome = outcome
        pendingById.remove(pending.id)
        pending.session.pendingByKey.remove(pending.idempotencyKey)
        pending.session.queued.removeAll { it is QueueItem.AcquireItem && it.pending === pending }
        pending.session.completedByKey[pending.idempotencyKey] =
            Completed(pending.execution, pending.requirement, outcome)
        changed.signalAll()
    }

    private fun drop(session: Session) {
        sessionsById.remove(session.id)
        session.completedByKey.clear()
        for (pending in pendingById.values.filter { it.session === session }) {
            complete(pending, ToolResolution.Refused(ToolRefusal.Unavailable("provider-gone")))
        }
        changed.signalAll()
    }

    /**
     * Drops the sessions whose lease lapsed, then fails the asks whose deadline passed.
     *
     * The order is the information the run gets: a session that is gone says so, and only an
     * ask on a session that is still alive is a timeout. A completed outcome is kept after its
     * ask timed out only until the ask is released or the session goes: within that life a
     * repeated ask with the same key reads the same refusal instead of asking again.
     */
    private fun sweep() {
        val now = clock()
        for (session in sessionsById.values.filter { now - it.lastSeen > limits.leaseMillis }) {
            drop(session)
        }
        for (pending in pendingById.values.filter { now >= it.deadline }) {
            complete(pending, ToolResolution.Refused(ToolRefusal.Unavailable("provider-timeout")), expired = true)
        }
    }

    private fun unknownSessionForPoll() =
        ToolPollOutcome.Refused("provider-session-unknown", "no such session for this credential")

    private fun unknownSessionForAnswer() =
        ProviderSessionOutcome.Refused("provider-session-unknown", "no such session for this credential")

    // ------------------------------------------------------------------ rules

    /** The judgement of a grant: the materialization it earns, or the breach it committed. */
    private sealed interface GrantJudgement {
        data class Accepted(val materialization: ToolMaterialization) : GrantJudgement

        data class Breached(val reason: String, val detail: String, val refusal: ToolRefusal) : GrantJudgement
    }

    /**
     * Whether the grant described by [revision] and [descriptor] satisfies [requirement].
     *
     * A revision that is not a legal label, a descriptor that does not build a materialization,
     * or a materialization that fails [ToolMaterialization.verificationRefusal] breaches: the
     * provider is refused and the ask fails with the refusal the descriptor earned. No detail
     * quotes a path the descriptor carried.
     */
    private fun grantJudgement(
        requirement: ToolRequirement,
        revision: String?,
        descriptor: ServiceToolDescriptor?,
    ): GrantJudgement {
        if (revision.isNullOrEmpty() || revision.length > MAX_REVISION_LENGTH ||
            revision.any { it.isISOControl() }
        ) {
            val refusal = ToolRefusal.InvalidDescriptor(requirement, "the definition revision is not legal")
            return GrantJudgement.Breached("revision-not-legal", refusal.message, refusal)
        }
        if (descriptor == null) {
            val refusal = ToolRefusal.InvalidDescriptor(requirement, "the answer carries no descriptor")
            return GrantJudgement.Breached("answer-without-descriptor", refusal.message, refusal)
        }
        val materialization = try {
            ToolMaterialization(
                release = ToolRelease(
                    name = descriptor.name,
                    version = descriptor.version,
                    digest = Digest(descriptor.digest),
                ),
                root = descriptor.root,
                binDirectories = descriptor.binDirectories,
                exports = descriptor.exports,
            )
        } catch (_: IllegalArgumentException) {
            val refusal = ToolRefusal.InvalidDescriptor(requirement, "the descriptor does not hold its shape")
            return GrantJudgement.Breached("descriptor-not-legal", refusal.message, refusal)
        }
        val refusal = materialization.verificationRefusal(requirement)
        if (refusal != null) {
            val reason = when (refusal) {
                is ToolRefusal.VersionMismatch -> "answer-version-mismatch"
                is ToolRefusal.DigestMismatch -> "answer-digest-mismatch"
                else -> "answer-descriptor-invalid"
            }
            return GrantJudgement.Breached(reason, refusal.message, refusal)
        }
        return GrantJudgement.Accepted(materialization)
    }

    /** The refusal a denial earns for [requirement]: the controller's case, in the run's types. */
    private fun denialRefusal(requirement: ToolRequirement, denial: ServiceToolDenial?): ToolRefusal =
        when (denial) {
            ServiceToolDenial.NotInstalled -> ToolRefusal.NotInstalled(requirement)
            ServiceToolDenial.InvalidDescriptor ->
                ToolRefusal.InvalidDescriptor(requirement, "the provider declared the installation invalid")

            is ServiceToolDenial.VersionMismatch -> ToolRefusal.VersionMismatch(requirement, denial.installedVersion)
            is ServiceToolDenial.DigestMismatch -> digestMismatchRefusal(requirement, denial.actualDigest)
            is ServiceToolDenial.Unavailable -> ToolRefusal.Unavailable(denial.reason)
            null -> ToolRefusal.Unavailable("provider-denied")
        }

    private fun digestMismatchRefusal(requirement: ToolRequirement, actualDigest: String): ToolRefusal {
        val actual = try {
            Digest(actualDigest)
        } catch (_: IllegalArgumentException) {
            return ToolRefusal.InvalidDescriptor(requirement, "the provider denial could not be read")
        }
        val expected = requirement.digest ?: actual
        return ToolRefusal.DigestMismatch(requirement, expected, actual)
    }

    private companion object {
        const val SLICE_MILLIS = 25L
        const val MAX_AWAIT_SLICES = 400
        const val MAX_REVISION_LENGTH = 64

        /** How many expired request ids a session remembers so a late answer is told apart. */
        const val MAX_EXPIRED_REMEMBERED = 16
    }
}
