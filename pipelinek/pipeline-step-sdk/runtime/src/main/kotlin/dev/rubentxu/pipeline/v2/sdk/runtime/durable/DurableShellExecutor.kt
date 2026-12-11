package dev.rubentxu.pipeline.v2.sdk.runtime.durable

import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskTerminal
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The durable shell, using ProcessBuilder + setsid.
 *
 * The executor is the seam, and a launch returns what it produced ([LaunchedShell])
 * instead of leaving it in fields for a later,
 * separate step to read back. A seam needs both sides, so there is no separate
 * launch contract that a unit-test double could implement: the class that
 * launches is the class that owns it.
 * ## State Machine
 * LAUNCHING → RUNNING → COMPLETE | LOST | LAUNCH_FAILED | TIMED_OUT
 * ## Control Directory Layout
 * The names and paths of the control directory belong to
 * [ShellProtocolLayout]. They are not spelled out here on purpose: a layout
 * written twice — once in prose and once in code — is a layout that can
 * disagree with the code, and the disagreement is silent.
 *  Invariant (CRITICAL)
 * User script content NEVER appears in argv. This holds by construction: the
 * script is written to its own file, the wrapper refers to that file by path
 * only and never embeds its content, and the launch's argv is
 * `[setsid, bash, wrapper.sh]`.
 * ## Jenkins-Faithful Cookie Kill (DEVIATION from old nohup pattern)
 * The kill mechanism mirrors Jenkins (BourneShellScript.java + FileMonitoringTask.stop
 * + ProcessTree):
 * 1. LAUNCH: argv = [setsid, bash, wrapper.sh] — no -c, no -f, no -w.
 *    setsid execs bash in place → JVM child PID == PGID == SID.
 * 2. PIPELINE_OP_COOKIE=__pipeline_protected__ (sentinel) inherited by wrapper + heartbeat.
 * 3. Wrapper OVERWRITES the sentinel with `PIPELINE_OP_COOKIE=<real>` where real = opId
 *    (embedded in file, not argv). The cookie-scan kill uses the REAL cookie, not the sentinel.
 * 4. Watchdog and launcher cleanup share one termination authority: own processes are
 *    discovered by the real cookie in /proc environ (same-UID), by membership in the
 *    launcher-created session and by descent from the leader, and each is signalled by its
 *    own pid only while its pid still names the enumerated process — never by group, because
 *    a negative-pid kill reaches only the one group it names.
 * 5. Sentinel cookie initially protects wrapper machinery (heartbeat + result-writer);
 *    the wrapper overwrites it before the watchdog scans.
 * Durable sh Pattern</a>
 * @see <a href=""> - nohup+setsid detachment</a>
 * @see <a href=""> - Text-File-Busy workaround</a>
*/
class DurableShellExecutor {

    /** Polling interval for result.txt checks (100ms) */
    private val pollIntervalMs = 100L


    /**
     * Launches a durable shell step with optional stdout capture.
     *
     * The launch itself belongs to [ShellProcessLauncher]: the argv, the environment and the
     * routing of the child's two output descriptors are that component's work. This method is the
     * façade's seam onto it, and it keeps ONE thing here that the launcher must not know: the
     * agent's rendezvous. The rendezvous IS a component now — [AgentRendezvous] — and it still
     * arrives as a callback, so the launcher decides WHEN it runs (between the builder's
     * configuration and the child's start, because opening a FIFO for write blocks until a reader
     * appears) without knowing WHAT the agent is.
     *
     * @param controlDir The control directory path.
     * @param scriptContent The user's shell script.
     * @param opId The operation ID.
     * @param config The durable shell configuration.
     * @param request What the execution asked for: the environment, the sandbox, the workspace
     *   root and whether stdout is captured. The launch takes the REQUEST and not its pieces, so
     *   it cannot be called with an environment from one execution and a sandbox from another.
     * @return The launch: the child AND the transcript state that belongs to it.
*/
    private fun launch(
        controlDir: Path,
        scriptContent: String,
        opId: String,
        config: DurableShConfig,
        request: DurableShellExecutionRequest,
        // Wrap factory applied to EACH child's
        // stream BEFORE any byte reaches its sink. The factory must return a
        // chunk-boundary-safe redacting stream (StreamingRedactor).
        // Null = explicit legacy/test composition (raw transcript, unredacted).
        transcriptRedactor: ((java.io.InputStream) -> java.io.InputStream)? = null,
        // One sink per channel. Null entries mean "this composition has no destination
        // for that channel", which the launch treats as "pump it to the control-dir file" rather
        // than as a request to discard it — a missing sink must never become a dropped byte.
        channelSinks: Map<ProcessOutputChannel, ProcessOutputSink> = emptyMap(),
    ): LaunchedShell = ShellProcessLauncher(opId = opId, config = config).launch(
        controlDir = controlDir,
        scriptContent = scriptContent,
        request = request,
        transcriptRedactor = transcriptRedactor,
        channelSinks = channelSinks,
        attachRendezvous = { protocol ->
            AgentRendezvous(opId = opId, config = config).rendezvous(protocol)
        },
    )


    fun pollResult(controlDir: Path, timeoutMs: Long): Int? {
        val resultFile = ShellProtocolLayout(controlDir).resultFile
        val deadline = if (timeoutMs > 0) System.currentTimeMillis() + timeoutMs else Long.MAX_VALUE

        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(resultFile)) {
                return try {
                    Files.readString(resultFile).trim().toInt()
                } catch (e: Exception) {
                    null
                }
            }
            Thread.sleep(pollIntervalMs)
        }
        return null
    }

    fun isAlive(controlDir: Path, process: ProcessHandle): Boolean {
        val cookieFile = ShellProtocolLayout(controlDir).cookieFile

        // Check 1: cookie file exists
        if (!Files.exists(cookieFile)) {
            return false
        }

        // Check 2: PID still running
        return try {
            process.isAlive
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Gives up the control directory of an execution that ended.
     *
     * The RULE that says what survives is [ShellResourceCleanup]'s; this method is the executor's
     * compatible façade over it.
    */
    fun cleanup(controlDir: Path, exitCode: Int) {
        cleanup(controlDir, exitCode, keepTranscriptLog = false)
    }

    /**
     * When [keepTranscriptLog] is set (plain JENKINS_LOG
     * projection), a successful cleanup deletes everything in the control dir
     * EXCEPT console.log, which the production consumer streams lazily and then
     * deletes itself. Capture-mode callers keep the default (full delete).
     *
     * A failed execution keeps its directory WHOLE: the exit code, the timeout marker and the
     * heartbeat are the protocol's evidence, and the reconciler reads them to tell an expired
     * execution from a lost one.
     *
     * A directory that still holds its CAPTURE is kept too, and for the same reason: the
     * captured value's only durable copy is that file, and the journal does not hold the value
     * until after the execution ended. Releasing the directory here would destroy a value that
     * nobody recorded yet, and a resumed run would find a hole where the value was. The
     * confirmation releases it (see [confirmCapture]).
     *
     * The fact that decides it is the capture's own presence, read from the filesystem: the
     * directory holds a capture or it does not, and nothing else has to be told for the rule to
     * be applied.
    */
    fun cleanup(controlDir: Path, exitCode: Int, keepTranscriptLog: Boolean) {
        ShellResourceCleanup(controlDir).dispose(
            exitCode = exitCode,
            keepTranscriptLog = keepTranscriptLog,
            capturePending = Files.exists(ShellProtocolLayout(controlDir).outputFile),
        )
    }

    /**
     * The legacy wrapper builder, kept as this executor's compatible façade.
     *
     * It renders the same wrapper the launch does, and it binds the protocol's paths through
     * [ShellProtocolLayout] just like the launch, so it cannot publish the exit code anywhere
     * the executor does not poll for it. It takes the script path as an argument because the
     * caller's own protocol may place the script elsewhere.
*/
    fun buildWrapper(controlDir: Path, scriptPath: Path, config: DurableShConfig): String {
        val protocol = ShellProtocolLayout(controlDir)
        return ShellLaunchPreparation(
            protocol = protocol,
            opId = "legacy",
            heartbeatCheckInterval = config.heartbeatCheckInterval,
            pumpedViaAgent = false,
        ).wrapperContent(scriptPath)
    }

    /**
     * Reads the captured stdout of [controlDir] and, under
     * [CaptureRetainPolicy.READ_THEN_DELETE], disposes of the channel afterwards.
     *
     * The VALUE comes from [ShellCapturedStdout], the authority the resumed path reads too, so
     * a fresh execution and a resumed one publish the same text for the same file. What stays
     * HERE is the RETENTION, which is this executor's to own: under
     * [CaptureRetainPolicy.READ_THEN_DELETE] the channel is disposed of here and nowhere else.
     *
     * The DEFAULT is [DurableShConfig.CAPTURE_RETAIN_POLICY_DEFAULT], and that is the ONE home of
     * the decision: the reader's default parameter and the configuration's default are the same
     * fact, so a caller that names no policy gets the policy the product ships. The default is
     * not a detail: the channel is the captured value's only durable home, and the journal does
     * not hold that value until after the execution ended. Disposing of it at the reading
     * destroys the evidence of an execution that DID happen, and a resumed run then finds a hole
     * where the value was. The default therefore leaves it where it is, and the confirmation
     * releases it.
     *
     * The RESULT is a [CapturedStdoutRead], and it is a closed set of facts. A channel that could
     * not be READ, and a channel that could not be DISPOSED of, are facts of their own: this
     * method reports them and never answers with an empty text on their behalf. An empty text is
     * the answer to "the program printed nothing", and a failure to read is not that.
     *
     * Per: read AFTER result.txt (poll result.txt first)
     * Per: single-flight dispose (when captureRetainPolicy == READ_THEN_DELETE)
     * Per: never answers with an empty text on behalf of a failure
     *
     * @param controlDir The control directory path.
     * @param captureRetainPolicy Whether to dispose of the channel after reading it.
     * @param limitBytes The most bytes the value may hold. The default is the product's limit,
     *   [ShellCapturedStdout.MAX_CAPTURED_STDOUT_BYTES]; the parameter exists so that the refusal
     *   can be exercised without writing the limit's worth of bytes.
     * @return What is known about the captured stdout: nothing was recorded, a value was read, the
     *   channel could not be read, or the value was read and the channel could not be disposed of.
*/
    fun readOutputText(
        controlDir: Path,
        captureRetainPolicy: CaptureRetainPolicy = DurableShConfig.CAPTURE_RETAIN_POLICY_DEFAULT,
        limitBytes: Long = ShellCapturedStdout.MAX_CAPTURED_STDOUT_BYTES,
    ): CapturedStdoutRead {
        val content = try {
            ShellCapturedStdout.read(controlDir, limitBytes)
        } catch (e: IOException) {
            return CapturedStdoutRead.Unreadable(reason = e.refusalReason())
        }
        if (content == null) {
            return CapturedStdoutRead.Absent
        }
        // The disposal happens once, after the reading, and only under the policy that asks for
        // it. A refusal here does not un-read the value: the value was read, and the refusal is
        // a fact about the channel, not about the text.
        if (captureRetainPolicy == CaptureRetainPolicy.READ_THEN_DELETE) {
            try {
                Files.deleteIfExists(ShellProtocolLayout(controlDir).outputFile)
            } catch (e: IOException) {
                return CapturedStdoutRead.NotDisposed(text = content, reason = e.refusalReason())
            }
        }
        return CapturedStdoutRead.Present(content)
    }

    /**
     * Canonical durable-shell execution seam. The closed return type permits
     * only terminal outcomes; lifecycle snapshots never escape this module.
     *
     * ## What this refuses, and when
     *
     * A request that asks for the captured stdout AND for the ingest agent is refused here,
     * BEFORE the child exists: the two modes cannot both hold the stdout (the capture wants the
     * exact bytes as a typed value, the agent wants the sanitized bytes as the durable
     * transcript), and while the agent owns the child's stdout the capture's channel has no
     * writer, so the value would be lost and published as an empty string. The refusal is a
     * terminal like any other, with its own code, and it leaves nothing behind on the disk.
     *
     * The two modes that DO go together are unaffected: a capture without the agent keeps its
     * channel, and the agent without a capture keeps owning both channels.
*/
    fun executeTerminal(
        controlDir: Path,
        scriptContent: String,
        opId: String,
        shOptions: ShOptions,
        config: DurableShConfig = DurableShConfig.fromSystemProperties(),
        transcriptRedactor: ((java.io.InputStream) -> java.io.InputStream)? = null,
        channelSinks: Map<ProcessOutputChannel, ProcessOutputSink> = emptyMap(),
    ): DurableTaskTerminal {
        val request = DurableShellExecutionRequest(
            timeoutMs = shOptions.timeoutMs ?: 0L,
            env = shOptions.env,
            sandbox = shOptions.sandbox,
            workspaceRoot = shOptions.workspaceRoot,
            captureStdout = shOptions.captureStdout,
            outputProjection = if (shOptions.captureStdout) {
                DurableShellOutputProjection.CAPTURE_FILE
            } else {
                DurableShellOutputProjection.JENKINS_LOG
            },
            timeoutCompletion = DurableShellTimeoutCompletion.KILL_RESULT,
        )

        // The admission of the two modes that cannot both hold the stdout. The capture asks for
        // the EXACT bytes as a typed value and the ingest agent asks for the SANITIZED bytes as
        // the durable transcript; while the agent owns the child's stdout the capture's channel
        // has no writer, so the value would be an absence — and an absence the published
        // projection turns into an empty string, which is the answer to "the program printed
        // nothing". The refusal happens HERE, before the launch: a refusal that came after the
        // child ran would have executed a program whose value nobody could publish.
        //
        // The three facts are read with the SAME functions the launch reads them with, so the
        // admission cannot disagree with the routing: what is refused here is exactly what would
        // have lost the value.
        val pumpedThroughJvm = ShellProcessLauncher.pumpsThroughJvm(
            hasRedactor = transcriptRedactor != null,
            channelSinkCount = channelSinks.size,
        )
        if (ShellProcessLauncher.captureIsIncompatibleWithTheAgent(
                captureStdout = request.captureStdout,
                pumpedViaAgent = config.pumpedViaAgent,
                pumpedThroughJvm = pumpedThroughJvm,
            )
        ) {
            return ShellTerminalDecision(opId = opId, controlDir = controlDir).forInadmissibleCapture()
        }

        return executeCore(
            controlDir = controlDir,
            scriptContent = scriptContent,
            opId = opId,
            config = config,
            channelSinks = channelSinks,
            transcriptRedactor = transcriptRedactor,
            request = request,
        )
    }

    private fun executeCore(
        controlDir: Path,
        scriptContent: String,
        opId: String,
        config: DurableShConfig,
        request: DurableShellExecutionRequest,
        transcriptRedactor: ((java.io.InputStream) -> java.io.InputStream)? = null,
        channelSinks: Map<ProcessOutputChannel, ProcessOutputSink> = emptyMap(),
    ): DurableTaskTerminal {
        var exitCode = -1
        var process: ProcessHandle? = null
        var launched = false
        // The watch: the deadline of this execution and the request to stop it. It owns the two
        // marks of an expired execution — the latch it publishes and the flag it persists — and
        // the consequences of an expiry.
        val watchdog = ShellWatchdog(
            controlDir = controlDir,
            opId = opId,
            timeoutMs = request.timeoutMs,
            completion = request.timeoutCompletion,
        )
        // The launch: the child AND the transcript state that belongs to it. The verdict on the
        // transcript is computed from THIS launch's pumps and sinks, so there is no ambient state
        // left for two executions to exchange.
        var launchedShell: LaunchedShell? = null
        // The classification: which terminal this execution publishes, given what is known about
        // how it ended. The executor gathers the facts; the decision owns the rules.
        val decision = ShellTerminalDecision(opId = opId, controlDir = controlDir)

        try {
            // Step 1: Launch
            // Environment is injected via pb.environment.putAll in launch
            val shell = launch(
                controlDir,
                scriptContent,
                opId,
                config,
                request,
                transcriptRedactor,
                channelSinks,
            )
            launchedShell = shell
            process = shell.handle
            launched = true

            // Step 2: Arm the watch and poll for the result.
            // The watch is armed right after the launch: it asks for the child's death, and the
            // child is already detached, because the launcher started it with `setsid` and that
            // put it in its own session. There is no detachment step of its own to wait for, and
            // no probe to run: the launch's own argv already demanded the tool the detachment
            // needs, and a host without it fails the launch with the launch's own refusal.
            watchdog.arm(process)

            // The poll's ceiling: the execution's own time plus the grace the kill needs. An
            // execution with NO deadline has no ceiling at all — it waits until the wrapper
            // publishes a result or ends without publishing one. The ceiling is measured on the
            // MONOTONIC clock, because a wall-clock jump must not end an execution's wait.
            val ceilingNanos = watchdog.pollDeadlineMs()?.let { millis ->
                System.nanoTime() + millis * ShellWatchdog.NANOS_PER_MILLI
            }
            // The poll reads the wrapper's state from the two facts the launch holds: the cookie
            // it publishes and the child this launch started. The child is the wrapper itself, so
            // its death and its exit code are the wrapper's own.
            val polled = shellResultPoll(controlDir, pollIntervalMs, shell).await(ceilingNanos) {
                watchdog.timedOut()
            }

            // TMO race guard: under CPU load the watch's kill lands AFTER the poll already
            // read a (misleading) wrapper exit code — the killed script's bash continued, echoed
            // `done` and wrote result.txt 0 just before the SIGKILL, while the watch had not yet
            // published. Without this bounded settle the terminal is classified Exited(0) →
            // success, defeating FAILED_TIMEOUT. The watch is given a bounded window to publish
            // its latch before classifying — and only once the deadline has passed, because
            // before it there is no kill to race with.
            watchdog.settle()

            // The persisted flag file is the AUTHORITATIVE timeout marker (written BEFORE the
            // kill). The latch depends on the watch thread's scheduling AND on the kill's
            // completion (KILL_RESULT), so on a loaded 2-core runner it can lose the race against
            // a wrapper that writes result.txt after its child was killed. If the flag file
            // exists, the run timed out regardless of the exit code.
            val timedOut = watchdog.timedOut()

            // Cancel the watch if it is still running
            watchdog.stop()

            // The exit code the cleanup and the transcript's fate are read from. It is the code
            // the wrapper PUBLISHED, or -1 when it published none: a code nobody wrote must not
            // be passed off as one that was observed.
            if (polled is ShellPollOutcome.Published) {
                exitCode = polled.exitCode
            }

            // The authority on the expiry is read once, at the end, and it wins over whatever
            // the poll saw: a wrapper that publishes an exit code after its child was killed
            // does not get to decide whether the execution succeeded.
            val outcome = if (timedOut) ShellPollOutcome.Expired else polled

            // Drain the transcript pumps BEFORE projecting, so the last sanitized bytes have reached
            // the durable authority before the step is reported.
            // Every channel's pump is drained, not just one. Joining a single pump would
            // let stderr still be in flight when the step is reported, and a reader tailing the
            // stderr stream would see the step finish before its last bytes arrive.
            // `drainTranscriptPumps` is not `forEach { join }`. It waits AND then asks whether
            // the wait succeeded, because a join that times out returns exactly like one that
            // completed and the difference between them is the whole difference between a complete
            // transcript and a plausible one.
            // A persistence or drain refusal is a step failure, not a warning. The bytes left the
            // pipe when the pump read them, so a transcript that is short, ordered and plausible is
            // the worst possible outcome; it has to be reported rather than returned.
            // The verdict is computed from THIS launch: its pumps are drained first, and a refusal
            // from them subsumes whatever its sinks recorded in the meantime.
            transcriptVerdict(shell, config)?.let { refusal ->
                // The classification owns the rule: a refusal of the output is a step failure and
                // says WHICH of the two things went wrong.
                return decision.forOutputRefusal(refusal)
            }

            // The terminal carries NO console transcript. The bytes belong to the Output
            // Plane and are read through OutputReadPort; a terminal that carried them would be a
            // second copy of an observable authority, and in-memory at that. capturedStdout stays
            // exactly what it always claimed to be: the typed VALUE requested by returnStdout,
            // present only in capture mode.
            val capturedStdout = when (request.outputProjection) {
                DurableShellOutputProjection.CAPTURE_FILE -> readOutputText(controlDir, config.captureRetainPolicy)
                // No capture was asked for, so nobody recorded anything: the absence is the
                // observation, and it is not a value.
                DurableShellOutputProjection.JENKINS_LOG -> CapturedStdoutRead.Absent
            }

            // When the watchdog triggered, the
            // terminal is a timeout REGARDLESS of the wrapper exit code. The race
            // evidence: the killed child's surviving bash wrote result.txt=0 after
            // the SIGKILL; classifying Exited(0) marked the run success AND the
            // success-path cleanup deleted the control dir (removing the
            // authoritative timeout.flag). A wrapper exit code published after its
            // child was killed is not a legitimate completion; timeout abort wins.
            // The rule belongs to the classification, not to this call site.
            return decision.forPollOutcome(
                outcome = outcome,
                captured = capturedStdout,
            )
        } catch (e: LinuxRequiredException) {
            throw e
        } catch (e: Exception) {
            // The same authority the terminal uses: an execution that expired and then failed
            // is a timeout, not a lost task. The reconciler reads the same flag, so the
            // terminal agrees with it instead of contradicting it.
            return decision.forFailure(
                launched = launched,
                timedOut = watchdog.timedOut(),
                cause = e,
            )
        } finally {
            // The release of the launch's resources and the disposal of the control
            // directory are [ShellResourceCleanup]'s; the executor hands it the facts it
            // already holds.
            //
            // Release the warmup fds so the agent can
            // see EOF. The child has already exited (pollResult returned
            // before we got here, or the failure path took over), so the
            // child's O_WRONLY is already closed; the warmup is the only
            // writer on the FIFO. Closing it leaves 0 writers, the agent's
            // read returns EOF, and the agent exits cleanly.
            // `kill -9` of the runtime (the spike test) skips this finally
            // block. The OS releases the warmup fds on JVM death, so the
            // invariant still holds: at the moment the runtime dies the
            // child is alive (the test holds GO until after the kill), the
            // child becomes the only writer, and the agent's read continues
            // until the child exits and the kernel closes its O_WRONLY.
            val resources = ShellResourceCleanup(controlDir)
            resources.release(launchedShell)
            // Cleanup based on final state. A watchdog timeout is a failure, not a
            // success: the surviving wrapper can publish exit code 0 after its child
            // was SIGKILLed, so cleanup MUST NOT read that code as success and
            // delete the control dir (which would erase the authoritative
            // timeout.flag). The decision is the watch's, and it follows the same
            // authority the terminal followed.
            //
            // The release goes through this class's own door, so the rule that says
            // what survives is applied in ONE place: a directory that still holds its
            // capture is kept, because the journal does not hold that value until
            // after this method returns. The confirmation releases it (see
            // [confirmCapture]).
            cleanup(
                controlDir = controlDir,
                exitCode = watchdog.cleanupExitCode(exitCode),
                keepTranscriptLog = watchdog.keepsTranscriptLog(exitCode, request.outputProjection),
            )
        }
    }

    /**
     * The journal confirmed the execution: the capture's home may go.
     *
     * The captured value reaches the journal AFTER the execution ended, so the control directory
     * that holds it outlives the execution itself until this confirmation arrives. That is the
     * whole point of the deferral: a process that dies between the end of the execution and the
     * journal's write leaves the capture where a resumed run can still read it, instead of
     * leaving a hole where the value used to be.
     *
     * The RULE that says what may be disposed of is still [ShellResourceCleanup]'s, and this
     * method does not restate it: the outcome is read from the protocol's own file, the rule
     * decides, and an outcome nobody published keeps the directory as evidence.
     *
     * The call is idempotent: confirming twice disposes of the directory once, and confirming a
     * directory that is already gone is a no-op.
     *
     * @param controlDir The control directory of the confirmed execution.
     * @return Whether the capture's home was released. `false` means the directory was kept: the
     *   execution did not publish a result, or it published a failure, and its evidence stays.
     */
    fun confirmCapture(controlDir: Path): Boolean {
        val protocol = ShellProtocolLayout(controlDir)
        val published = try {
            if (!Files.exists(protocol.resultFile)) {
                null
            } else {
                Files.readString(protocol.resultFile).trim().toIntOrNull()
            }
        } catch (_: IOException) {
            null
        }
        // Nobody published an outcome: the execution's fate is unknown, so the directory is kept.
        if (published == null) return false
        // The timeout marker is the DURABLE authority on an expiry, and it is written before the
        // kill: a wrapper that published a zero AFTER its child was killed did not succeed. The
        // confirmation folds it the same way the executor's own release folds it, or it would
        // dispose of the very evidence that tells an expired execution from a lost one.
        val expired = Files.exists(protocol.timeoutFlag)
        val exitCode = ShellWatchdog.exitCodeForCleanup(expired, published)
        val cleanup = ShellResourceCleanup(controlDir)
        val fate = ShellResourceCleanup.fateOf(exitCode = exitCode, keepTranscriptLog = false, capturePending = false)
        if (fate is ShellResourceCleanup.ControlDirFate.Retained) return false
        cleanup.dispose(exitCode = exitCode, keepTranscriptLog = false, capturePending = false)
        return true
    }
}

/**
 * What the filesystem said when it refused.
 *
 * The class of the failure names WHAT refused and its message names WHERE it refused: an access
 * refusal carries the path it would not touch, and a path on its own does not say that the
 * refusal was one. A failure with no message of its own still names its class, so the reason is
 * never empty and never says less than the refusal did.
 */
private fun IOException.refusalReason(): String =
    "${javaClass.simpleName}: ${message ?: "the operation was refused without a message"}"

