package dev.rubentxu.pipeline.v2.sdk.runtime.durable

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The one authority that ends this operation's own processes, shared by the launcher's cleanup of
 * a refusal and by the watchdog's deadline kill.
 *
 * ## Three identities that are not one
 *
 * A process has three numbers here, and confusing them is the defect this object exists to close:
 *
 *  - the PID names ONE process, and the kernel recycles it: after that process ends, the same
 *    number can name somebody else's process. A pid alone is therefore never authority to signal;
 *    the start time read from `/proc/<pid>/stat` is what says the pid still names the process
 *    that was enumerated.
 *  - the PGID names a process GROUP. `kill` with a negative pid signals the group whose id is the
 *    absolute value — that one group, and no other. A shell under job control puts each job in a
 *    group of its own, so a child of this operation can live in a group the leader's pid does not
 *    name.
 *  - the SID names a SESSION. No system call signals a session: there is no `kill` that reaches
 *    every group inside one. Session membership is a DISCOVERY axis — read from the session field
 *    of `/proc/<pid>/stat` — never a signal target.
 *
 * The child this product launches is made a session leader by `setsid`, so its pid, group and
 * session all start equal. That equality is only the starting point: the wrapper dies, a job
 * changes group inside the session, or a grandchild calls `setsid` and leaves the session
 * altogether. A termination that signals only `-<leader pid>` reaches the leader's initial group
 * and misses every one of those.
 *
 * ## What is signalled, and how it is recognised as ours
 *
 * The unit of termination is therefore each OWN process, signalled by its own pid, one by one. A
 * process is ours when at least one discovery axis names it and every identity check still holds:
 *
 *  - the environment carries this operation's cookie ([ownProcessCandidates] parameter `cookie`),
 *    which a process inherits from the wrapper that exported it;
 *  - it belongs to the session the launcher created for this operation (parameter `sessionId`),
 *    which is how the wrapper itself — whose initial environment carries the sentinel cookie, not
 *    the real one — is still found after it exported the real value;
 *  - it is a descendant of the leader while the leader lives (parameter `leaderPid`).
 *
 * Every axis is limited to processes of this user's uid, and this JVM is never a candidate. Before
 * a process is signalled, its identity is re-read: the start time must still be the enumerated
 * one and the uid must still match, so a pid the kernel recycled in between is never signalled. A
 * zombie counts as gone, because it will never run again and signalling it decides nothing. A
 * process that changed group, session or parent since enumeration is still the same process when
 * its start time matches — which is exactly the case a group signal misses.
 *
 * ## Bounds and outcome
 *
 * The wait is bounded on the monotonic clock: a grace after the SIGTERM phase, then a wait after
 * the SIGKILL phase, and one more bounded sweep-and-wait when validated own processes survive the
 * first kill. The outcome is the observable result of the sweep — which pids were signalled and
 * which own processes are still there — so a caller decides what a survivor means instead of
 * reading a wait that ended as a promise the processes are gone.
 */
internal object ShellProcessTermination {

    /** How often a bounded wait re-reads whether the enumerated processes are gone. */
    const val TERMINATION_POLL_MS: Long = 50L

    /**
     * One process as `/proc/<pid>/stat` reports it.
     *
     * @property pid The process id.
     * @property state The one-letter state from field 3 of the stat line.
     * @property processGroupId The PGID from field 5: the group this process currently belongs to.
     * @property sessionId The SID from field 6: the session this process currently belongs to.
     * @property startTimeTicks Field 22: when this process started, in clock ticks since boot. Two
     *   processes that successively hold the same pid have different values, which is what makes
     *   the pair (pid, start time) an identity and the pid alone not one.
     */
    internal data class ProcStat(
        val pid: Long,
        val state: Char,
        val processGroupId: Long,
        val sessionId: Long,
        val startTimeTicks: Long,
    )

    /**
     * One enumerated own process, held by its identity.
     *
     * The group and session are the values at enumeration time and are discovery facts only: the
     * signal goes to the pid, and only while the start time still matches.
     *
     * @property pid The process id.
     * @property startTimeTicks The start time that says this pid still names this process.
     * @property processGroupId The group the process belonged to when it was enumerated.
     * @property sessionId The session the process belonged to when it was enumerated.
     */
    internal data class Candidate(
        val pid: Long,
        val startTimeTicks: Long,
        val processGroupId: Long,
        val sessionId: Long,
    )

    /**
     * What one sweep did and what is still there.
     *
     * @property signaledPids The pids a signal was delivered to, in the order they were signalled.
     * @property survivorPids The enumerated own processes still alive and still themselves when the
     *   last bounded wait ended. Empty means the sweep ended every process it enumerated.
     */
    internal data class TerminationOutcome(
        val signaledPids: List<Long>,
        val survivorPids: List<Long>,
    ) {

        /** Whether no enumerated own process survived the sweep. */
        fun allGone(): Boolean = survivorPids.isEmpty()
    }

    /**
     * Parses one `/proc/<pid>/stat` line into the fields the discovery axes read.
     *
     * Field 2 is the command name in parentheses and may itself contain spaces and closing
     * parentheses, so the fields are read from the LAST closing parenthesis: what follows it is
     * state (field 3) at index 0, ppid (4) at 1, pgrp (5) at 2, session (6) at 3, and starttime
     * (22) at index 19. A line too short to hold those, or with a non-numeric value where a number
     * is required, answers null: an unreadable process is never discovered, and never signalled.
     *
     * @param pid The pid the line was read from.
     * @param statText The full contents of `/proc/<pid>/stat`.
     * @return The parsed fields, or null when the line does not parse.
     */
    fun parseProcStat(pid: Long, statText: String): ProcStat? {
        val lastParen = statText.lastIndexOf(')')
        if (lastParen < 0) return null
        val fields = statText.substring(lastParen + 1).trim().split(Regex("\\s+"))
        if (fields.size <= START_TIME_FIELD_INDEX) return null
        val state = fields[0].firstOrNull() ?: return null
        return ProcStat(
            pid = pid,
            state = state,
            processGroupId = fields[PROCESS_GROUP_FIELD_INDEX].toLongOrNull() ?: return null,
            sessionId = fields[SESSION_FIELD_INDEX].toLongOrNull() ?: return null,
            startTimeTicks = fields[START_TIME_FIELD_INDEX].toLongOrNull() ?: return null,
        )
    }

    /** The stat of [pid] as the kernel reports it now, or null when it cannot be read. */
    private fun procStat(pid: Long): ProcStat? = try {
        parseProcStat(pid, File("/proc/$pid/stat").readText())
    } catch (_: Exception) {
        null
    }

    /** The candidate [pid] is right now, or null when its stat cannot be read. */
    fun captureCandidate(pid: Long): Candidate? = procStat(pid)?.let { stat ->
        Candidate(
            pid = stat.pid,
            startTimeTicks = stat.startTimeTicks,
            processGroupId = stat.processGroupId,
            sessionId = stat.sessionId,
        )
    }

    /**
     * Whether [candidate] still names the same live process it named at enumeration.
     *
     * The start time must still match — a recycled pid answers false, and is never signalled — the
     * uid must still be this user's, and the process must not be a zombie. Group, session and
     * parent may have changed; none of those is part of the identity.
     */
    fun isSameLiveProcess(candidate: Candidate): Boolean {
        val current = procStat(candidate.pid) ?: return false
        if (current.state == ZOMBIE_STATE) return false
        if (current.startTimeTicks != candidate.startTimeTicks) return false
        val selfUid = uidOf("self") ?: return false
        return uidOf(candidate.pid.toString()) == selfUid
    }

    /**
     * Every own process the discovery axes can see right now, each held by its identity.
     *
     * A process qualifies when it runs under this user's uid and at least one axis names it: its
     * environment carries [cookie], its session is [sessionId], or it descends from [leaderPid]
     * while that leader lives. [excludedPid] — this JVM — is never returned. Axes that are null
     * discover nothing, and a scan that cannot read its own uid discovers nothing either: failing
     * closed here means signalling nobody, never signalling everybody.
     *
     * @param cookie The operation's real cookie value, or null when no cookie axis is available.
     * @param sessionId The session the launch created, retained as a number even after its leader
     *   and its initial group are gone, or null when no session axis is available yet.
     * @param leaderPid The leader's pid for the descendant axis, or null when there is no leader.
     * @param excludedPid The pid that is never a candidate: this JVM.
     * @return The candidates, one per pid.
     */
    fun ownProcessCandidates(
        cookie: String?,
        sessionId: Long?,
        leaderPid: Long?,
        excludedPid: Long,
    ): List<Candidate> {
        val selfUid = uidOf("self") ?: return emptyList()
        val descendantPids = descendantPidsOf(leaderPid)
        val candidates = mutableListOf<Candidate>()
        val entries = try {
            File("/proc").listFiles()
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        for (entry in entries) {
            if (!entry.isDirectory) continue
            val pid = entry.name.toLongOrNull() ?: continue
            if (pid == excludedPid) continue
            val stat = procStat(pid) ?: continue
            if (uidOf(entry.name) != selfUid) continue
            val discovered = (sessionId != null && stat.sessionId == sessionId) ||
                pid in descendantPids ||
                (cookie != null && hasCookie(entry.name, cookie))
            if (!discovered) continue
            candidates += Candidate(
                pid = stat.pid,
                startTimeTicks = stat.startTimeTicks,
                processGroupId = stat.processGroupId,
                sessionId = stat.sessionId,
            )
        }
        return candidates
    }

    /** The pids descending from [leaderPid] while it lives; empty when it is gone or unreadable. */
    private fun descendantPidsOf(leaderPid: Long?): Set<Long> {
        if (leaderPid == null) return emptySet()
        return try {
            ProcessHandle.of(leaderPid)
                .map { handle -> handle.descendants().toList().map { it.pid() }.toSet() }
                .orElse(emptySet())
        } catch (_: Exception) {
            emptySet()
        }
    }

    /** The uid of the process named [pid], from its `/proc/<pid>/status`. Null when unreadable. */
    private fun uidOf(pid: String): Long? = try {
        File("/proc/$pid/status").readText().lines()
            .mapNotNull { line ->
                if (line.startsWith("Uid:")) {
                    line.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull()
                } else {
                    null
                }
            }
            .firstOrNull()
    } catch (_: Exception) {
        null
    }

    /**
     * Whether the process's environment carries [cookie] as its operation.
     *
     * `/proc/<pid>/environ` is null-separated and unreadable for another user's process, which is
     * one more reason the scan is limited to this user's processes in the first place.
     */
    private fun hasCookie(pid: String, cookie: String): Boolean = try {
        val environFile = File("/proc/$pid/environ")
        if (!environFile.exists() || !environFile.canRead()) {
            false
        } else {
            val environContent = String(environFile.readBytes(), Charsets.UTF_8)
            environContent.split('\u0000').any { pair ->
                pair.startsWith("PIPELINE_OP_COOKIE=") &&
                    pair.substring("PIPELINE_OP_COOKIE=".length) == cookie
            }
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Ends every own process the axes can find, in bounded phases, and reports what happened.
     *
     * The phases are a SIGTERM to each validated pid, a grace of [termGraceMs], a SIGKILL to each
     * validated pid of a FRESH enumeration — so a process that changed group, changed session or
     * was spawned after the first enumeration is still reached, and the sweep never depends on
     * the leader's initial group existing — a bounded wait of [killWaitMs], and, when validated
     * own processes survive that wait, one more fresh sweep and bounded wait. Discovery is
     * repeated, never signalled on stale facts: every signal is preceded by the identity re-read
     * in [isSameLiveProcess], and every wait ends by its bound on the monotonic clock.
     *
     * @param cookie The operation's real cookie value, or null when no cookie axis is available.
     * @param sessionId The launch's session, retained as a number. Null derives it from the first
     *   enumerated candidate's session, which is how a caller that holds only the cookie reaches
     *   the wrapper the cookie axis cannot see.
     * @param leader The leader as captured when it started, so the leader itself is signalled by
     *   its launch-time identity even if every axis has stopped naming it. Null when uncaptured.
     * @param leaderPid The leader's pid for the descendant axis, or null when there is no leader.
     * @param excludedPid The pid that is never signalled: this JVM.
     * @param termGraceMs How long the SIGTERM phase is given before the SIGKILL phase replaces it.
     * @param killWaitMs How long each SIGKILL phase is given to take effect.
     * @return Which pids were signalled and which enumerated own processes survive.
     */
    fun terminateOwnProcesses(
        cookie: String?,
        sessionId: Long?,
        leader: Candidate?,
        leaderPid: Long?,
        excludedPid: Long,
        termGraceMs: Long,
        killWaitMs: Long,
    ): TerminationOutcome {
        val signaledPids = linkedSetOf<Long>()
        // This JVM's own session is never a discovery axis: it is not the session the launch
        // created, and enumerating it would name every process that shares the JVM's session.
        // A caller that hands it over — a leader identity captured before `setsid` ran, while
        // the child still sat in the JVM's session — loses the axis, never gains the JVM's
        // session-mates as candidates.
        val ownSessionId = procStat(excludedPid)?.sessionId
        val requestedSessionId = sessionId?.takeIf { it != ownSessionId }
        val discovered = ownProcessCandidates(cookie, requestedSessionId, leaderPid, excludedPid)
        val withLeader = listOfNotNull(leader) + discovered
        val effectiveSessionId = requestedSessionId
            ?: withLeader.firstOrNull()?.sessionId?.takeIf { it != ownSessionId }
        val firstWave = if (effectiveSessionId != null && effectiveSessionId != requestedSessionId) {
            (withLeader + ownProcessCandidates(cookie, effectiveSessionId, leaderPid, excludedPid))
                .distinctBy { it.pid }
        } else {
            withLeader.distinctBy { it.pid }
        }
        if (firstWave.isEmpty()) {
            return TerminationOutcome(signaledPids = emptyList(), survivorPids = emptyList())
        }
        signalCandidates(firstWave, forcibly = false, signaledPids)
        awaitGone(firstWave, termGraceMs)
        val secondWave = (
            firstWave + ownProcessCandidates(cookie, effectiveSessionId, leaderPid, excludedPid)
            ).distinctBy { it.pid }
        signalCandidates(secondWave, forcibly = true, signaledPids)
        var survivors = awaitGone(secondWave, killWaitMs)
        if (survivors.isNotEmpty()) {
            val sweep = (
                secondWave + ownProcessCandidates(cookie, effectiveSessionId, leaderPid, excludedPid)
                ).distinctBy { it.pid }
            signalCandidates(sweep, forcibly = true, signaledPids)
            survivors = awaitGone(sweep, killWaitMs)
        }
        return TerminationOutcome(
            signaledPids = signaledPids.toList(),
            survivorPids = survivors.map { it.pid },
        )
    }

    /**
     * Signals each candidate by its own pid — SIGTERM, or SIGKILL when [forcibly] — but only
     * while it is still the same live process. A candidate whose identity no longer holds is
     * skipped and is not reported as signalled.
     */
    private fun signalCandidates(
        candidates: List<Candidate>,
        forcibly: Boolean,
        signaledPids: MutableSet<Long>,
    ) {
        for (candidate in candidates) {
            if (!isSameLiveProcess(candidate)) continue
            val delivered = try {
                ProcessHandle.of(candidate.pid)
                    .map { handle -> if (forcibly) handle.destroyForcibly() else handle.destroy() }
                    .orElse(false)
            } catch (_: Exception) {
                false
            }
            if (delivered) signaledPids += candidate.pid
        }
    }

    /**
     * Waits, bounded, until no candidate is the same live process, and answers the survivors.
     *
     * The bound is measured on the monotonic clock and the wait re-reads identity rather than
     * liveness of a handle, so a recycled pid counts as gone — the process that was enumerated
     * ended — and is never waited on as if it were the survivor.
     */
    private fun awaitGone(candidates: List<Candidate>, timeoutMs: Long): List<Candidate> {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var survivors = candidates.filter { isSameLiveProcess(it) }
        while (survivors.isNotEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(TERMINATION_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            survivors = candidates.filter { isSameLiveProcess(it) }
        }
        return survivors
    }

    /** Index of field 5 (pgrp) among the fields that follow the command name. */
    private const val PROCESS_GROUP_FIELD_INDEX = 2

    /** Index of field 6 (session) among the fields that follow the command name. */
    private const val SESSION_FIELD_INDEX = 3

    /** Index of field 22 (starttime) among the fields that follow the command name. */
    private const val START_TIME_FIELD_INDEX = 19

    /** The stat state letter of a zombie: ended, awaiting its parent, never to run again. */
    private const val ZOMBIE_STATE = 'Z'
}
