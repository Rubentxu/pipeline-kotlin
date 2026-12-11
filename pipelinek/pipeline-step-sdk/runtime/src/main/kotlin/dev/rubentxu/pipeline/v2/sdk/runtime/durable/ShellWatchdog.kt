package dev.rubentxu.pipeline.v2.sdk.runtime.durable

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The watch over one durable shell's time, and the request to stop it.
 *
 * ## What this owns
 *
 * The DEADLINE and the TERMINATION: when the execution's time is up, the mark that says so and the
 * request that the child stops. Nothing else. The verdict that an expired execution expired at
 * all is [timedOut]'s; the terminal that verdict becomes belongs to [ShellTerminalDecision], the
 * result of the execution to the executor, the transcript to [TranscriptDrain], and the names of
 * the protocol to [ShellProtocolLayout].
 *
 * ## This is a signalling site, not an executor
 *
 * The product reaches for a process in FOUR places, and this is the one that does not create one:
 * the `kill` this class sends are SIGNALS, not work. It creates no child, owns no child, and is
 * not the adapter of `DurableTaskRuntime`.
 *
 * The distinction matters because the child it stops was launched by [ShellProcessLauncher] and is
 * not this class's to run: this one decides WHEN the execution must stop. How the stopping is
 * done — which processes are this operation's own and how each is signalled — is the shared
 * termination authority in [ShellProcessTermination], the same one the launcher's cleanup uses:
 * a signal addressed to a process group reaches only that group, so neither site signals a group
 * or a session; each own process is signalled by its own pid while its start time still names
 * it. The deadline of the durable shell is therefore HERE, and the deadline of the generic task
 * route is NOT — that route has its own timeout and its own tree kill, because its child is a
 * direct child of the JVM rather than a session leader.
 *
 * What is therefore THIS class's own: the authority of the expiry (the flag) and the escalation
 * to SIGKILL through that shared authority. What is NOT this class's: the child's launch, the
 * classification of the terminal, and the release of the resources.
 *
 * ## The two facts, and why they are not one
 *
 * There are two marks of an expired execution and they are NOT the same fact:
 *
 *  - the LATCH ([fired]): the watch published that it fired. It depends on the watch thread's
 *    scheduling AND on the kill having completed, so it can lose a race against a wrapper that
 *    publishes an exit code after its child was killed.
 *  - the FLAG ([timedOut]): the `timeout.flag` file, written BEFORE the kill. It is the
 *    authority, because it survives the race: a flag that exists means the execution expired,
 *    whatever the exit code says.
 *
 * The executor asks the authority while it polls (so a poll is not cut short by a mark that is
 * not yet durable) and asks it again once the poll is over (so a race that the latch lost is not
 * reported as a success). Both readings live here, so there is one owner of the difference.
 *
 * ## What this does NOT own
 *
 * The CLASSIFICATION of a terminal — "exited", "expired", "failed" — is [ShellTerminalDecision]'s
 * work, and the resources' release is [ShellResourceCleanup]'s. This class says what expired
 * means; it does not decide which terminal to publish, and it does not delete anything.
 */
internal class ShellWatchdog(
    controlDir: Path,
    private val opId: String,
    private val timeoutMs: Long,
    private val completion: DurableShellTimeoutCompletion,
) {

    /** The names of the protocol. The timeout marker belongs to the layout, not to this class. */
    private val protocol = ShellProtocolLayout(controlDir)

    /** The latch: the watch fired and published its outcome. */
    private val fired = AtomicBoolean(false)

    /** The watch's timer. Null when the execution has no deadline. */
    private var timer: Thread? = null

    /**
     * When the watch was armed, on the monotonic clock. Null when the execution has no deadline.
     *
     * It is the instant the deadline is measured from, and it is what tells the settle window
     * whether the deadline has ALREADY passed — which is the only moment the race it closes can
     * happen.
     */
    private var armedAtNanos: Long? = null

    /**
     * The launched child's identity as captured when the watch was armed.
     *
     * Anchoring it at arm time, not at fire time, is what separates the leader from a later
     * process the kernel may have given the same pid: by the time the deadline passes the leader
     * may be dead and its pid recycled, and only the start time captured while it certainly
     * lived tells the two apart.
     */
    private var leaderCandidate: ShellProcessTermination.Candidate? = null

    /**
     * Arms the watch.
     *
     * An execution without a deadline has no watch: the timer is not created, and every
     * question this class answers is answered "no" until the authority says otherwise.
     *
     * @param process The child. The cookie scan finds the real process tree on its own, so this
     *   is only the child the execution launched.
     */
    fun arm(process: ProcessHandle) {
        if (!ShellWatchdog.watchArmed(timeoutMs)) {
            return
        }
        // The leader's identity is anchored HERE, while the launch is fresh: the pair
        // (pid, start time) captured now is what later says a recycled pid is not the leader.
        leaderCandidate = ShellProcessTermination.captureCandidate(process.pid())
        armedAtNanos = System.nanoTime()
        timer = Thread(
            {
                try {
                    Thread.sleep(timeoutMs)
                    // Timeout triggered - write flag BEFORE kill
                    writeTimeoutFlag()
                    // Jenkins-faithful cookie scan kill
                    // DEVIATION: Jenkins core has no SIGKILL escalation; our FAILED_TIMEOUT
                    // Determinism requires it per spec (process-tree kill, no zombies)
                    val killResult = killWithCookieScan(opId, process)
                    fired.set(ShellWatchdog.watchCompleted(killResult, completion))
                } catch (_: InterruptedException) {
                    // Normal interruption - timeout was cancelled
                } catch (_: Exception) {
                    // Fallback to destroyForcibly if cookie scan fails
                    try {
                        process.destroyForcibly()
                    } catch (_: Exception) {}
                    fired.set(true)
                }
            },
            "durable-sh-watchdog-$opId",
        ).apply { start() }
    }

    /**
     * Stops the watch.
     *
     * Interrupting the timer is how a deadline that did NOT arrive is cancelled: the timer wakes
     * up, sees the interruption, and publishes nothing.
     */
    fun stop() {
        timer?.interrupt()
    }

    /**
     * The authority on "this execution expired": the latch, or the persisted flag.
     *
     * The flag file is written BEFORE the kill, so it exists even when the watch was killed
     * before it could publish, and even when the wrapper published an exit code of its own after
     * its child was killed. A flag that exists means the execution expired, whatever the exit
     * code says.
     *
     * Reading the authority also LATCHES it: once the flag has been seen, the fact that the
     * execution expired is settled for the rest of the execution.
     */
    fun timedOut(): Boolean {
        val expired = ShellWatchdog.runExpired(fired.get(), Files.exists(protocol.timeoutFlag))
        if (expired) {
            fired.set(true)
        }
        return expired
    }

    /**
     * Gives the watch a bounded window to publish its latch — but only once the deadline has
     * PASSED.
     *
     * The race this closes: under CPU load the watch's kill lands AFTER the poll already read a
     * (misleading) wrapper exit code — the killed script's bash continued, echoed `done` and
     * wrote result.txt 0 just before the SIGKILL, while the watch had not yet published. Without
     * this bounded settle the terminal is classified Exited(0) → success, defeating the timeout.
     *
     * That race needs the deadline to have passed: before it, the watch has not fired and there
     * is nothing to race with. And the wait used to be unconditional, so EVERY execution with a
     * deadline paid two seconds of sleeping for a kill that was never coming. The window is now
     * opened by the deadline and not by the call.
     */
    fun settle() {
        val armedAt = armedAtNanos ?: return
        if (System.nanoTime() - armedAt < timeoutMs * NANOS_PER_MILLI) {
            return
        }
        val settleDeadline = System.nanoTime() + SETTLE_WINDOW_MS * NANOS_PER_MILLI
        while (!fired.get() && System.nanoTime() < settleDeadline) {
            Thread.sleep(SETTLE_POLL_MS)
        }
    }

    /**
     * The ceiling of the poll: the execution's own time plus the grace the kill needs.
     *
     * Null when the execution has no deadline: an execution that was asked not to time out is
     * not abandoned by a clock the operator never set.
     */
    fun pollDeadlineMs(): Long? = ShellWatchdog.pollDeadlineFor(timeoutMs)

    /**
     * The exit code the cleanup receives.
     *
     * An expired execution is a failure: the surviving wrapper can publish exit code 0 after its
     * child was SIGKILLed, so the cleanup MUST NOT read that code as success and delete the
     * control dir — which would erase the authoritative timeout flag.
     */
    fun cleanupExitCode(exitCode: Int): Int = ShellWatchdog.exitCodeForCleanup(timedOut(), exitCode)

    /**
     * Whether the transcript is kept for a reader.
     *
     * The transcript is kept only for a plain (JENKINS_LOG) projection that SUCCEEDED: the
     * production consumer streams it after this method returns and deletes it itself. An expired
     * execution keeps nothing: its control dir is the evidence.
     */
    fun keepsTranscriptLog(exitCode: Int, projection: DurableShellOutputProjection): Boolean =
        ShellWatchdog.keepsTranscriptFor(timedOut(), exitCode, projection)

    /**
     * Writes the timeout.flag file to signal that the watchdog triggered.
     * Per: timeout.flag MUST be written BEFORE kill to ensure
     * the reconciler can distinguish TIMED_OUT from LOST.
     */
    private fun writeTimeoutFlag() {
        try {
            Files.writeString(
                protocol.timeoutFlag,
                System.currentTimeMillis().toString(),
            )
        } catch (_: Exception) {
            // The watchdog must still attempt process cleanup if its marker cannot be persisted.
        }
    }

    /**
     * Ends this operation's own processes through the shared termination authority.
     *
     * Discovery is by the real cookie in the environment, by membership in the launched child's
     * session and by descent from that child, and each discovered process is signalled by its
     * own pid — SIGTERM first, then SIGKILL after a bounded grace — only while its start time
     * still names the enumerated process. No signal here is addressed to a process group: a
     * negative-pid `kill` reaches the members of ONE group, so a job the shell placed in a group
     * of its own inside the same session, or a grandchild that called `setsid` and left the
     * session, would survive a group signal addressed to the leader's group. The session id is
     * retained as a number and read from `/proc` statistics; it is never a signal target, and
     * the sweep does not depend on the leader's initial group still existing.
     *
     * The child handle anchors the leader's identity (see [leaderCandidate]) and its descendants
     * while it lives; the handle itself is otherwise not needed, because the scan finds the real
     * process tree on its own. When the sweep finds nothing to signal, the answer is false, which
     * under [DurableShellTimeoutCompletion.KILL_RESULT] is not a timeout.
     *
     * @param opId The operation ID (real cookie value).
     * @param leader The launched child the watch was armed with.
     * @return true when at least one own process was signalled.
     */
    private fun killWithCookieScan(opId: String, leader: ProcessHandle): Boolean {
        val anchoredLeader = leaderCandidate
            ?: ShellProcessTermination.captureCandidate(leader.pid())
                ?.takeIf { it.sessionId == it.pid }
        val outcome = ShellProcessTermination.terminateOwnProcesses(
            cookie = opId,
            sessionId = anchoredLeader?.sessionId?.takeIf { it == anchoredLeader.pid } ?: leader.pid(),
            leader = anchoredLeader,
            leaderPid = leader.pid(),
            excludedPid = ProcessHandle.current().pid(),
            termGraceMs = SOFT_KILL_GRACE_MS,
            killWaitMs = KILL_WAIT_DEADLINE_MS,
        )
        return outcome.signaledPids.isNotEmpty()
    }

    internal companion object {

        /** The grace the poll allows on top of the execution's own time, for the kill to land. */
        const val POLL_GRACE_MS: Long = 30_000L

        /** The bounded window the watch is given to publish its latch before the terminal is read. */
        const val SETTLE_WINDOW_MS: Long = 2_000L

        /** How often the settle window looks at the latch. */
        const val SETTLE_POLL_MS: Long = 50L

        /**
         * The grace the TERM is given before the escalation replaces it with the KILL.
         *
         * This is the window in which the child is EXPECTED to die on its own, so the wait is a
         * grace and not a decision: the escalation is what decides, and it reads the tree when
         * the grace ends.
         */
        const val SOFT_KILL_GRACE_MS: Long = 500L

        /** How long the escalation waits for the tree to die after the KILL. */
        const val KILL_WAIT_DEADLINE_MS: Long = 3_000L

        /** How often the escalation looks at the tree while it waits for it to die. */
        const val KILL_WAIT_POLL_MS: Long = 100L

        /** How many nanoseconds a millisecond is. Durations are measured on the monotonic clock. */
        const val NANOS_PER_MILLI: Long = 1_000_000L

        /**
         * Whether the execution has a watch at all.
         *
         * Zero means no deadline, and an execution without a deadline has no watch: there is
         * nothing to fire and nothing to cancel.
         */
        fun watchArmed(timeoutMs: Long): Boolean = timeoutMs > 0

        /**
         * The ceiling of the poll, or null when the execution has no deadline.
         *
         * With a deadline it is the execution's own time plus the grace the kill needs: the poll
         * must outlast the watch, or it would give up while the child is still being killed.
         *
         * WITHOUT a deadline there is no ceiling. There was one — an hour — and it made
         * "no timeout" mean "one hour, and then a made-up exit code": the poll gave up on an
         * execution that was still running and published the exit code -1, a number no wrapper
         * ever wrote. The wait of an execution with no deadline now ends when the protocol says
         * it ends: the wrapper publishes a result, or it ends without publishing one.
         */
        fun pollDeadlineFor(timeoutMs: Long): Long? = if (watchArmed(timeoutMs)) {
            timeoutMs + POLL_GRACE_MS
        } else {
            null
        }

        /**
         * Whether the execution expired.
         *
         * The flag wins over the latch being absent: the flag is written BEFORE the kill, so it
         * exists in the window where the watch has fired but has not yet published.
         */
        fun runExpired(fired: Boolean, flagPresent: Boolean): Boolean = fired || flagPresent

        /**
         * Whether the watch's attempt counts as the timeout.
         *
         * [DurableShellTimeoutCompletion.KILL_RESULT] follows the kill's own result — a kill that
         * found nothing to kill is not a timeout. [DurableShellTimeoutCompletion.WATCHDOG_ATTEMPT]
         * follows the attempt: the deadline passed, and that is the fact.
         */
        fun watchCompleted(
            killResult: Boolean,
            completion: DurableShellTimeoutCompletion,
        ): Boolean = when (completion) {
            DurableShellTimeoutCompletion.KILL_RESULT -> killResult
            DurableShellTimeoutCompletion.WATCHDOG_ATTEMPT -> true
        }

        /**
         * The exit code the cleanup receives.
         *
         * An expired execution is a failure (-1), whatever the wrapper published: the surviving
         * wrapper can publish 0 after its child was killed, and a cleanup that reads that 0 as a
         * success deletes the control dir — and with it the authoritative timeout flag.
         */
        fun exitCodeForCleanup(timedOut: Boolean, exitCode: Int): Int = if (timedOut) -1 else exitCode

        /**
         * Whether the transcript is kept for a reader.
         *
         * Only a plain (JENKINS_LOG) projection that SUCCEEDED keeps its transcript: the
         * production consumer streams it afterwards and deletes it itself. An expired execution
         * keeps nothing — its control dir is the evidence.
         */
        fun keepsTranscriptFor(
            timedOut: Boolean,
            exitCode: Int,
            projection: DurableShellOutputProjection,
        ): Boolean = !timedOut &&
            exitCode == 0 &&
            projection == DurableShellOutputProjection.JENKINS_LOG
    }
}
