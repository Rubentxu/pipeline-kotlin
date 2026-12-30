package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ProcessOutputRefusal
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.CapturedRun
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The facts a checkout is decided with, read by [GitProbe] before anything
 * is executed.
 *
 * **The guarantee.** A remote that was asked and did not answer is a FAILED
 * fact carrying the failure it stopped with — never a declared commit,
 * never "not consulted", and never read as a branch that does not exist. A
 * remote that was not asked is not asked. And a tree whose state could not
 * be read is UNKNOWN, not clean.
 *
 * **Why a double of the ports and one check of the real wiring.** The
 * guarantee lives in how the probe translates the two ports' answers, so
 * the ports are doubled with the exact answers that decide it here. The
 * executor consumer is then asked twice: once with the probe's remote port
 * doubled, to see the failure reach the caller unchanged and stop every
 * command, and once with the default wiring, to see the real poll over the
 * module's process double produce the same stop. A test against a real
 * repository would exercise git rather than this translation.
 */
class GitProbeTest {

    @TempDir
    lateinit var temp: Path

    @Test
    fun `a remote failure is a failed fact and the tree is not read`() {
        val failure = IllegalStateException("Authentication failed or host unreachable")
        var statusCalls = 0
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.failure(failure) },
            command = GitCommandPort { _, _ ->
                statusCalls++
                captured(stdout = "")
            },
        )
        existingCheckout()

        val state = probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = true, selection())

        val remote = state.remote
        assertTrue(
            remote is GitRemoteFact.Failed,
            "a remote that did not answer has to travel as a failure, not as an absent " +
                "branch: $remote",
        )
        assertSame(
            failure,
            (remote as GitRemoteFact.Failed).error,
            "the failure the remote stopped with is the failure the caller has to classify",
        )
        assertEquals(
            GitLocalState.UNKNOWN,
            state.localState,
            "the tree was not read, and not-read is UNKNOWN — a clean tree here would be " +
                "a fact nobody established",
        )
        assertTrue(state.treeExists, "the checkout is there; only the remote failed")
        assertEquals(
            0,
            statusCalls,
            "the checkout stops at the remote failure, before any command runs against " +
                "the tree",
        )
    }

    @Test
    fun `a checkout that was told not to poll does not ask the remote`() {
        var remoteCalls = 0
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { _ ->
                remoteCalls++
                Result.success(REMOTE_SHA)
            },
            command = GitCommandPort { _, _ -> captured(stdout = " M tracked.txt\n") },
        )
        existingCheckout()

        val state = probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = false, selection())

        assertEquals(
            GitRemoteFact.NotConsulted,
            state.remote,
            "not consulted is its own fact: it must not share a value with a remote " +
                "that was consulted and declared nothing",
        )
        assertEquals(0, remoteCalls, "the remote port was invoked for a checkout told not to ask")
        assertEquals(
            GitLocalState.MODIFIED,
            state.localState,
            "the tree that is there is still read: poll=false publishes the local state",
        )
    }

    @Test
    fun `the declared head and the state of the tree travel together`() {
        var statusArgv: List<String>? = null
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.success(REMOTE_SHA) },
            command = GitCommandPort { args, _ ->
                statusArgv = args
                captured(stdout = " M tracked.txt\n")
            },
        )
        existingCheckout()

        val state = probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = true, selection())

        assertEquals(
            GitRemoteFact.Declared(REMOTE_SHA),
            state.remote,
            "the commit the remote declared for the declared branch",
        )
        assertEquals(
            GitLocalState.MODIFIED,
            state.localState,
            "the tracked content differs from the commit the tree holds",
        )
        assertTrue(state.treeExists)
        assertEquals(
            GitLocalState.statusArgv(workspace()),
            statusArgv,
            "the state is read with the status that leaves the untracked files out",
        )
    }

    @Test
    fun `a status that fails is an unknown tree, not a clean one`() {
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.success(REMOTE_SHA) },
            command = GitCommandPort { _, _ -> captured(stdout = "", exitCode = 128) },
        )
        existingCheckout()

        val state = probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = true, selection())

        assertEquals(
            GitLocalState.UNKNOWN,
            state.localState,
            "a tree nobody could inspect is not moved, so it is not read as clean",
        )
    }

    @Test
    fun `a status that throws is an unknown tree, not a clean one`() {
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.success(REMOTE_SHA) },
            command = GitCommandPort { _, _ -> throw IllegalStateException("no process") },
        )
        existingCheckout()

        val state = probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = true, selection())

        assertEquals(GitLocalState.UNKNOWN, state.localState)
    }

    @Test
    fun `a transcript refusal travels instead of reading as a clean tree`() {
        val refusal = GitTranscriptRefused(
            ProcessOutputRefusal.WriteFailed(
                detail = "the destination refused the bytes",
                cause = IllegalStateException("the sink is closed"),
            ),
        )
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.success(REMOTE_SHA) },
            command = GitCommandPort { _, _ -> throw refusal },
        )
        existingCheckout()

        assertThrows(GitTranscriptRefused::class.java) {
            probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = true, selection())
        }
    }

    @Test
    fun `no tree there means no tree to read`() {
        var statusCalls = 0
        val probe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.success(REMOTE_SHA) },
            command = GitCommandPort { _, _ ->
                statusCalls++
                captured(stdout = " M tracked.txt\n")
            },
        )

        val state = probe.probe(workspace(), gitDir(), emptyMap(), pollRequested = true, selection())

        assertFalse(state.treeExists, "there is no checkout at the workspace yet")
        assertEquals(
            GitLocalState.CLEAN,
            state.localState,
            "with no tree there is no tracked content that could be modified",
        )
        assertEquals(0, statusCalls, "a tree that is not there is not asked about")
        assertEquals(GitRemoteFact.Declared(REMOTE_SHA), state.remote)
    }

    @Test
    fun `the consumer receives the remote failure unchanged and runs nothing`() {
        val failure = IllegalStateException("Authentication failed or host unreachable")
        val git = FakeGit(remote = REMOTE_SHA, head = LOCAL_SHA)
        val executor = GitCheckoutFixtures.executor(git, temp)
        executor.gitProbe = GitProbe(
            remoteHead = GitRemoteHeadPort { Result.failure(failure) },
            command = GitCommandPort { _, _ -> captured(stdout = "") },
        )
        existingCheckout()

        val result = executor.execute(GitCheckoutFixtures.request(workspace(), poll = true))

        assertTrue(result.isFailure, "a remote that did not answer cannot publish a checkout")
        assertSame(
            failure,
            result.exceptionOrNull(),
            "the failure reaches the caller by type and identity, not rewritten as a " +
                "missing branch or a refusal",
        )
        assertFalse(
            result.exceptionOrNull() is GitCheckoutRefused,
            "a remote failure is not a refusal of the tree: nothing about the tree was " +
                "even read",
        )
        assertTrue(
            git.argvs.isEmpty(),
            "the checkout stopped at the failure: no command ran against the process " +
                "double. The commands were: ${git.argvs}",
        )
    }

    @Test
    fun `the real wiring stops the same way when the remote declares nothing`() {
        val git = FakeGit(remote = null, head = LOCAL_SHA)
        val executor = GitCheckoutFixtures.executor(git, temp)
        existingCheckout()

        val result = executor.execute(GitCheckoutFixtures.request(workspace(), poll = true))

        assertTrue(result.isFailure, "a remote that declared no commit cannot publish a checkout")
        assertTrue(
            result.exceptionOrNull()!!.message!!.contains("git ls-remote returned no commit"),
            "the failure is the real poll's, travelling through the real probe wiring; " +
                "it said: ${result.exceptionOrNull()!!.message}",
        )
        assertTrue(
            git.argvs.any { it.contains("ls-remote") },
            "the real poll asked the remote. The commands were: ${git.argvs}",
        )
        assertTrue(
            git.argvs.none { it.contains("status") || it.contains("fetch") || it.contains("checkout") },
            "the checkout stopped at the remote failure, before the tree was read or " +
                "moved. The commands were: ${git.argvs}",
        )
    }

    /** The workspace of this test: the only directory the checkout may write to. */
    private fun workspace(): Path = temp.resolve("workspace")

    /** The `.git` whose presence says a checkout is already there. */
    private fun gitDir(): Path = workspace().resolve(".git")

    /** A checkout that already exists at [workspace]: the `.git` directory is there. */
    private fun existingCheckout() {
        Files.createDirectories(gitDir())
    }

    private fun selection(): GitRemoteSelection = GitRemoteSelection(URL, "main")

    private companion object {
        const val URL = GitCheckoutFixtures.URL

        /** The commit the remote announced. */
        const val REMOTE_SHA = GitCheckoutFixtures.REMOTE_SHA

        /** The commit the local working tree holds. */
        const val LOCAL_SHA = GitCheckoutFixtures.LOCAL_SHA

        fun captured(stdout: String, exitCode: Int = 0): CapturedRun = CapturedRun(
            exitCode = exitCode,
            timedOut = false,
            cancelled = false,
            stdout = stdout,
            stderr = "",
        )
    }
}
