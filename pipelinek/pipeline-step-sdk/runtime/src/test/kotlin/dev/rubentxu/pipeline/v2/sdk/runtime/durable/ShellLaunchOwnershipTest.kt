package dev.rubentxu.pipeline.v2.sdk.runtime.durable

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Who owns a started child while its launch is still being prepared.
 *
 * **The guarantee.** A launch that has started its child owns that child until the launch
 * value is returned: if preparing the child's byte channels fails in between, the child is
 * ended and waited for, and no process is left behind without an owner. The ownership is of
 * the child's session, so it reaches a process the child started even when the child itself
 * has already ended: a background process the wrapper launched is ended by the cleanup of a
 * launch that fails after the wrapper's death, and not only while the wrapper is alive. A
 * channel nobody supplied a destination for falls back to the console transcript, and that
 * fallback creates the transcript file instead of requiring it to exist already.
 *
 * **The observable capacity it serves.** A step whose preparation fails publishes the
 * launch's refusal and leaves nothing running: no wrapper, no script and no grandchild
 * holding the control directory, the workspace or the machine after the failure was already
 * reported.
 *
 * **Why this instrument launches a child.** The fate of a started process cannot be read
 * from the routing decision, the way the sibling rows read it: it is observed by starting
 * the real child through the real launch, failing the preparation that runs after the
 * start, and then asking the operating system whether the processes are gone. The child is
 * the short, bounded kind the other launch rows already run: one echo, or one sleep the
 * cleanup is expected to cut short, always inside a wait with a deadline.
 *
 * **What this does not freeze.** The signal the cleanup sends and the length of the grace
 * it allows are the launch's own contract, measured here only by their outcome: the
 * processes are gone within the deadline, and the refusal is the launch's refusal.
 */
class ShellLaunchOwnershipTest {

    @Test
    fun `a missing sink falls back to a transcript the launch creates`() {
        assumeLinuxHost()
        val controlDir = Files.createTempDirectory("pipelinek-fallback-control")

        val launch = newLauncher("op-fallback").launch(
            controlDir = controlDir,
            scriptContent = "#!/bin/bash\necho fallback-marker\n",
            request = launchRequest(captureStdout = false),
            transcriptRedactor = { stream -> stream },
            channelSinks = emptyMap(),
            attachRendezvous = { emptyList() },
        )

        try {
            launch.handle.onExit().get(30, TimeUnit.SECONDS)
            launch.transcriptPumps.forEach { it.awaitFinish(TimeUnit.SECONDS.toMillis(10)) }
            assertTrue(
                launch.transcriptPumps.none { it.isAlive() },
                "a transcript pump is still running after the child exited",
            )

            val transcript = ShellProtocolLayout(controlDir).consoleLog
            assertTrue(
                Files.exists(transcript),
                "the fallback did not create the console transcript",
            )
            assertTrue(
                Files.readString(transcript).contains("fallback-marker"),
                "the child's bytes did not reach the fallback transcript",
            )
        } finally {
            launch.transcriptSinks.forEach { sink -> runCatching { sink.close() } }
            runCatching {
                if (launch.handle.isAlive) launch.handle.destroyForcibly()
            }
        }
    }

    @Test
    fun `an intermediate preparation failure ends the started child`() {
        assumeLinuxHost()
        val controlDir = Files.createTempDirectory("pipelinek-ownership-control")
        val childPidFile = controlDir.resolve("child.pid")
        val script = "#!/bin/bash\necho \$\$ > '$childPidFile'\nsleep 30\n"

        // The preparation fails only once the child has certainly started and recorded its
        // pid, so the failure is the intermediate one the guarantee is about: the child
        // exists, is running, and the launch has not returned anything that owns it yet.
        val failingRedactor: (InputStream) -> InputStream = {
            awaitAppears(childPidFile, TimeUnit.SECONDS.toMillis(10))
            error("the sink preparation failed")
        }

        var startedPids: List<Long> = emptyList()
        try {
            val refusal = assertThrows(
                IllegalStateException::class.java,
                {
                    newLauncher("op-ownership").launch(
                        controlDir = controlDir,
                        scriptContent = script,
                        request = launchRequest(captureStdout = false),
                        transcriptRedactor = failingRedactor,
                        channelSinks = emptyMap(),
                        attachRendezvous = { emptyList() },
                    )
                },
                "a launch whose preparation failed after the child started was not refused",
            )
            assertEquals(
                ShellProcessLauncher.launchRefusalMessage("op-ownership"),
                refusal.message,
                "the refusal is not the launch's own refusal",
            )

            assertTrue(
                Files.exists(childPidFile),
                "the child never recorded its pid, so its fate cannot be observed",
            )
            val scriptPid = Files.readString(childPidFile).trim().toLong()
            val cookieFile = ShellProtocolLayout(controlDir).cookieFile
            val wrapperPid = if (Files.exists(cookieFile)) {
                Files.readString(cookieFile).trim().toLongOrNull()
            } else {
                null
            }
            startedPids = listOfNotNull(scriptPid, wrapperPid)

            assertTrue(
                awaitDead(scriptPid, TimeUnit.SECONDS.toMillis(10)),
                "the started script process $scriptPid is still alive after the launch failed",
            )
            if (wrapperPid != null) {
                assertTrue(
                    awaitDead(wrapperPid, TimeUnit.SECONDS.toMillis(10)),
                    "the started wrapper process $wrapperPid is still alive after the launch failed",
                )
            }
        } finally {
            startedPids.forEach { pid ->
                runCatching {
                    ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                }
            }
        }
    }

    @Test
    fun `a background process that outlives the wrapper is ended when the launch fails after the wrapper died`() {
        assumeLinuxHost()
        val controlDir = Files.createTempDirectory("pipelinek-group-ownership-control")
        val backgroundPidFile = controlDir.resolve("background.pid")
        val scriptPidFile = controlDir.resolve("script.pid")
        val wrapperPidFile = controlDir.resolve("wrapper.pid")
        val cookieFile = ShellProtocolLayout(controlDir).cookieFile
        // The script starts a background process and ends at once, so the wrapper publishes
        // its result and ends while the background process is still running in the wrapper's
        // session. Nothing writes to the child's descriptors after that point. The wrapper's
        // pid is copied from the cookie file the wrapper wrote before running the script: the
        // wrapper removes that file as it ends, so a reader that arrives afterwards must
        // already hold the pid.
        val script = "#!/bin/bash\n" +
            "sleep 30 &\n" +
            "echo \$! > '$backgroundPidFile'\n" +
            "cat '$cookieFile' > '$wrapperPidFile'\n" +
            "echo \$\$ > '$scriptPidFile'\n" +
            "exit 0\n"

        // The preparation fails only once the wrapper has certainly ended: the background pid
        // is recorded and the wrapper's own process is gone, so at the failure the leader the
        // cleanup would gate on is already dead and only the background process is left. A
        // cleanup that reaches the background only through a live leader leaves it running,
        // and the assertion below is the row that turns red.
        val wrapperObservedGone = AtomicBoolean(false)
        val failingRedactor: (InputStream) -> InputStream = {
            awaitAppears(backgroundPidFile, TimeUnit.SECONDS.toMillis(10))
            awaitAppears(wrapperPidFile, TimeUnit.SECONDS.toMillis(10))
            wrapperObservedGone.set(awaitProcessGone(wrapperPidFile, TimeUnit.SECONDS.toMillis(10)))
            error("the sink preparation failed")
        }

        var startedPids: List<Long> = emptyList()
        try {
            val refusal = assertThrows(
                IllegalStateException::class.java,
                {
                    newLauncher("op-group-ownership").launch(
                        controlDir = controlDir,
                        scriptContent = script,
                        request = launchRequest(captureStdout = false),
                        transcriptRedactor = failingRedactor,
                        channelSinks = emptyMap(),
                        attachRendezvous = { emptyList() },
                    )
                },
                "a launch whose preparation failed after the wrapper ended was not refused",
            )
            assertEquals(
                ShellProcessLauncher.launchRefusalMessage("op-group-ownership"),
                refusal.message,
                "the refusal is not the launch's own refusal",
            )

            // The precondition is asserted, not assumed: if the wrapper had still been alive
            // when the preparation failed, ending the background process would prove nothing
            // about a cleanup that only acts through a live leader.
            assertTrue(
                wrapperObservedGone.get(),
                "the wrapper was still alive when the preparation failed, so the background fate cannot be observed",
            )

            assertTrue(
                Files.exists(backgroundPidFile),
                "the background process never recorded its pid, so its fate cannot be observed",
            )
            val backgroundPid = Files.readString(backgroundPidFile).trim().toLong()
            val scriptPid = if (Files.exists(scriptPidFile)) {
                Files.readString(scriptPidFile).trim().toLongOrNull()
            } else {
                null
            }
            startedPids = listOfNotNull(backgroundPid, scriptPid)

            assertTrue(
                awaitDead(backgroundPid, TimeUnit.SECONDS.toMillis(10)),
                "the background process $backgroundPid is still alive after the launch failed",
            )
            if (scriptPid != null) {
                assertTrue(
                    awaitDead(scriptPid, TimeUnit.SECONDS.toMillis(10)),
                    "the script process $scriptPid is still alive after the launch failed",
                )
            }
        } finally {
            startedPids.forEach { pid ->
                runCatching {
                    ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                }
            }
        }
    }

    /** The launcher under test, identified by the operation its child carries. */
    private fun newLauncher(opId: String): ShellProcessLauncher =
        ShellProcessLauncher(opId, DurableShConfig())

    /** A plain, uncaptured, unconfined request: the composition the fallback exists for. */
    private fun launchRequest(captureStdout: Boolean): DurableShellExecutionRequest =
        DurableShellExecutionRequest(
            timeoutMs = TimeUnit.SECONDS.toMillis(30),
            env = emptyMap(),
            sandbox = SandboxConfig(SandboxProfile.NONE),
            workspaceRoot = null,
            captureStdout = captureStdout,
            outputProjection = DurableShellOutputProjection.JENKINS_LOG,
            timeoutCompletion = DurableShellTimeoutCompletion.KILL_RESULT,
        )

    /** Skips the host that cannot run the child this instrument launches. */
    private fun assumeLinuxHost() {
        assumeTrue(
            System.getProperty("os.name", "").contains("linux", ignoreCase = true),
            "this host is not Linux, so a durable shell child cannot be observed here",
        )
    }

    /** Whether [pid] is gone, waited for at most [timeoutMs]. */
    private fun awaitDead(pid: Long, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val alive = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
            if (!alive) return true
            Thread.sleep(50)
        }
        return ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)
    }

    /**
     * Whether the process whose pid [pidFile] recorded is gone, waited for at most [timeoutMs].
     *
     * The pid is held by the reader before the process is asked about, because the files a
     * dying wrapper removes cannot be read afterwards. A process that ended is a zombie of
     * its parent until the parent waits for it, which nobody does while the preparation is
     * still running, and a zombie is gone for every purpose the cleanup decides on.
     */
    private fun awaitProcessGone(pidFile: Path, timeoutMs: Long): Boolean {
        val pid = Files.readString(pidFile).trim().toLongOrNull() ?: return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (processGone(pid)) return true
            Thread.sleep(50)
        }
        return processGone(pid)
    }

    /** Whether [pid] has ended: its `/proc` entry is gone, or it is a zombie awaiting its parent. */
    private fun processGone(pid: Long): Boolean {
        val stat = try {
            File("/proc/$pid/stat").readText()
        } catch (_: Exception) {
            return true
        }
        val afterComm = stat.substringAfterLast(')').trim()
        return afterComm.startsWith("Z")
    }

    /** Waits, bounded, for [file] to appear. */
    private fun awaitAppears(file: Path, timeoutMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
    }
}
