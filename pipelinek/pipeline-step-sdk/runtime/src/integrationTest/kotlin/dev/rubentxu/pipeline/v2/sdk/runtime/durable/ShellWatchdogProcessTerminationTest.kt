package dev.rubentxu.pipeline.v2.sdk.runtime.durable

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The watchdog's deadline kill, observed on real processes.
 *
 * **The guarantee.** When an execution expires, the watch ends this operation's own processes
 * through the shared termination authority: a background process in the leader's initial group,
 * a job the shell placed in a group of its own inside the same session, and a grandchild that
 * left the session with `setsid` are all ended, and a foreign process of the same user — under
 * another operation's cookie, in another session — is still alive afterwards.
 *
 * **The observable capacity it serves.** An expired step leaves nothing running: no leader, no
 * script and no grandchild holding the workspace or the machine after the timeout was already
 * the verdict. A group signal addressed to the leader would leave the second and third kinds
 * of process running behind that verdict.
 *
 * **Why this instrument launches processes.** The fate of a started process cannot be read
 * from the pure deadline decisions the sibling rows read: it is observed by starting a real
 * session leader that spawns the three kinds of child, arming the real watch with a short
 * deadline, and then asking the operating system whether each process is gone. The children
 * are bounded sleeps inside waits with deadlines, and the foreign control is started and ended
 * by this test alone.
 *
 * **What this does not freeze.** The signal sequence and the lengths of the graces are the
 * shared authority's contract, measured here only by their outcome: the own processes are gone
 * within the deadline and the foreign one is alive.
 */
class ShellWatchdogProcessTerminationTest {

    @Test
    fun `an expired execution ends its own processes in another group and in a new session`() {
        assumeLinuxHost()
        val controlDir = Files.createTempDirectory("pipelinek-watchdog-control")
        val sameGroupPidFile = controlDir.resolve("same-group.pid")
        val otherGroupPidFile = controlDir.resolve("other-group.pid")
        val newSessionPidFile = controlDir.resolve("new-session.pid")
        val leaderPidFile = controlDir.resolve("leader.pid")
        val leaderScript = controlDir.resolve("leader.sh")
        Files.writeString(
            leaderScript,
            "#!/bin/bash\n" +
                "sleep 30 &\n" +
                "echo \$! > '$sameGroupPidFile'\n" +
                "set -m\n" +
                "sleep 30 &\n" +
                "echo \$! > '$otherGroupPidFile'\n" +
                "set +m\n" +
                "setsid sleep 30 &\n" +
                "echo \$! > '$newSessionPidFile'\n" +
                "echo \$\$ > '$leaderPidFile'\n" +
                "sleep 30\n",
        )

        // A control process this operation does not own: same user, another operation's cookie,
        // the test JVM's own session. Started and ended by this test alone.
        val controlBuilder = ProcessBuilder("sleep", "30")
        controlBuilder.environment()["PIPELINE_OP_COOKIE"] = "other-operation-cookie"
        val control = controlBuilder.start()
        val controlPid = control.pid()

        val leaderBuilder = ProcessBuilder("setsid", "bash", leaderScript.toString())
        leaderBuilder.environment()["PIPELINE_OP_COOKIE"] = WATCHDOG_OPERATION
        leaderBuilder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        leaderBuilder.redirectError(ProcessBuilder.Redirect.DISCARD)
        val leader = leaderBuilder.start()
        val leaderPid = leader.pid()

        val observed = ConcurrentHashMap<String, ShellProcessTermination.ProcStat>()
        var startedPids: List<Long> = emptyList()
        try {
            observePid(sameGroupPidFile, "same-group", observed)
            observePid(otherGroupPidFile, "other-group", observed)
            observePid(newSessionPidFile, "new-session", observed)
            observePid(leaderPidFile, "leader", observed)
            statOf(controlPid)?.let { observed["control"] = it }
            startedPids = observed.values.map { it.pid }

            assertPreconditionsHold(observed, leaderPid, controlPid)

            val watchdog = ShellWatchdog(
                controlDir = controlDir,
                opId = WATCHDOG_OPERATION,
                timeoutMs = TimeUnit.SECONDS.toMillis(2),
                completion = DurableShellTimeoutCompletion.KILL_RESULT,
            )
            watchdog.arm(leader.toHandle())
            try {
                assertTrue(
                    awaitTimedOut(watchdog, TimeUnit.SECONDS.toMillis(20)),
                    "the watch never published the expiry, so the children's fate cannot be read",
                )
                assertTrue(
                    awaitDead(observed.getValue("same-group").pid, TimeUnit.SECONDS.toMillis(15)),
                    "the same-group process is still alive after the expiry",
                )
                assertTrue(
                    awaitDead(observed.getValue("other-group").pid, TimeUnit.SECONDS.toMillis(15)),
                    "the other-group process is still alive after the expiry",
                )
                assertTrue(
                    awaitDead(observed.getValue("new-session").pid, TimeUnit.SECONDS.toMillis(15)),
                    "the new-session process is still alive after the expiry",
                )
                assertTrue(
                    isAlive(controlPid),
                    "the foreign control process was signalled by a watch that was not its owner's",
                )
            } finally {
                watchdog.stop()
            }
        } finally {
            startedPids.forEach { pid ->
                runCatching {
                    ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                }
            }
            runCatching { leader.destroyForcibly() }
            runCatching { control.destroyForcibly() }
        }
    }

    /**
     * Asserts the identities the row is about, as preconditions: the other-group child is in the
     * leader's session but not its group, the setsid child leads its own session, the leader
     * leads the session the watch was armed with, and the control shares neither with it.
     */
    private fun assertPreconditionsHold(
        observed: ConcurrentHashMap<String, ShellProcessTermination.ProcStat>,
        leaderPid: Long,
        controlPid: Long,
    ) {
        val sameGroup = observed["same-group"]
        val otherGroup = observed["other-group"]
        val newSession = observed["new-session"]
        val leader = observed["leader"]
        val control = observed["control"]
        assertTrue(sameGroup != null, "the same-group process was never observed, so its fate cannot be read")
        assertTrue(otherGroup != null, "the other-group process was never observed, so its fate cannot be read")
        assertTrue(newSession != null, "the new-session process was never observed, so its fate cannot be read")
        assertTrue(leader != null, "the leader was never observed, so the session cannot be read")
        assertTrue(control != null, "the control process was never observed, so its survival cannot be read")
        assertEquals(
            leaderPid,
            leader!!.pid,
            "the leader script's record is not the launched leader, so the session under test is not the launched one",
        )
        assertEquals(leaderPid, leader.sessionId, "the launched leader does not lead its own session")
        assertEquals(leaderPid, sameGroup!!.processGroupId, "the same-group child is not in the leader's group")
        assertEquals(
            leaderPid,
            otherGroup!!.sessionId,
            "the other-group child left the session, so the row does not isolate a group change inside it",
        )
        assertTrue(
            otherGroup.processGroupId != leaderPid,
            "the other-group child is still in the leader's group, so a group signal would reach it",
        )
        assertEquals(newSession!!.pid, newSession.sessionId, "the setsid child does not lead its own session")
        assertTrue(isAlive(controlPid), "the control process was already dead, so its survival proves nothing")
        assertTrue(
            control!!.sessionId != leaderPid && control.processGroupId != leaderPid,
            "the control process shares the leader's session or group, so its survival proves nothing",
        )
    }

    /** Waits, bounded, for [pidFile] and records the stat of the process it names under [name]. */
    private fun observePid(
        pidFile: Path,
        name: String,
        observed: ConcurrentHashMap<String, ShellProcessTermination.ProcStat>,
    ) {
        awaitAppears(pidFile, TimeUnit.SECONDS.toMillis(10))
        val pid = Files.readString(pidFile).trim().toLongOrNull() ?: return
        statOf(pid)?.let { observed[name] = it }
    }

    /** Waits, bounded, for the watch to publish the expiry. */
    private fun awaitTimedOut(watchdog: ShellWatchdog, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (watchdog.timedOut()) return true
            Thread.sleep(50)
        }
        return watchdog.timedOut()
    }

    /** Whether [pid] is gone, waited for at most [timeoutMs]. */
    private fun awaitDead(pid: Long, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (!isAlive(pid)) return true
            Thread.sleep(50)
        }
        return !isAlive(pid)
    }

    /** Whether [pid] is a live, non-zombie process right now. */
    private fun isAlive(pid: Long): Boolean {
        val stat = statOf(pid) ?: return false
        if (stat.state == 'Z') return false
        return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }

    /** The stat of [pid] through the same parser the termination authority reads, or null. */
    private fun statOf(pid: Long): ShellProcessTermination.ProcStat? = try {
        ShellProcessTermination.parseProcStat(pid, File("/proc/$pid/stat").readText())
    } catch (_: Exception) {
        null
    }

    /** Waits, bounded, for [file] to appear. */
    private fun awaitAppears(file: Path, timeoutMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
    }

    /** Skips the host that cannot run the child this instrument launches. */
    private fun assumeLinuxHost() {
        assumeTrue(
            System.getProperty("os.name", "").contains("linux", ignoreCase = true),
            "this host is not Linux, so a durable shell child cannot be observed here",
        )
    }

    private companion object {
        /** The operation the watch under test expires: the cookie its leader's children carry. */
        const val WATCHDOG_OPERATION: String = "watchdog-operation"
    }
}
