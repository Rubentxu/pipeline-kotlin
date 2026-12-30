package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.GitCheckoutFailed
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ProcessOutputRefusal
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.CapturedRun
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The decision the checkout made, carried out by [GitActions].
 *
 * **The guarantee.** A proceeding decision runs its git effect at most
 * once — one clone, or one fetch and one materialisation — and publishes
 * only the commit read back from the tree afterwards: for an update that
 * commit must be the declared one, and for a clone it must exist at all.
 * A failure at any step stops the sequence there: nothing downstream of
 * it runs, no changelog is appended, and the failure travels with the
 * reason built next to the command that stopped. A refusal runs no
 * command at all, and a decision that names no commit to publish runs
 * none either.
 *
 * **Why a double of the ports and one check of the real wiring.** The
 * guarantee lives in the order the actions ask in and in what they do
 * with each answer, so the git port is doubled with the exact answers
 * that decide it here. The executor consumer is then asked twice: once
 * with the actions' port doubled, to see the failure reach the caller
 * unchanged, announced once, with nothing materialised after it; and
 * once with the default wiring over the module's process double, to see
 * the real clone and the real update each run exactly once. A test
 * against a real repository would exercise git rather than this order.
 */
class GitActionsTest {

    @TempDir
    lateinit var temp: Path

    @Test
    fun `an update downloads once, materialises once and publishes the read-back commit`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "rev-parse" -> captured(stdout = "$REMOTE_SHA\n")
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = actions.perform(
            decision = GitCheckoutDecision.Proceed(GitCheckoutOutcome.UPDATED, GitLocalState.CLEAN, REMOTE_SHA),
            workspace = workspace(),
            selection = selection(),
            env = emptyMap(),
            currentSha = LOCAL_SHA,
            appendChangelog = true,
            changelogFile = changelogFile(),
            transcript = null,
        )

        assertEquals(
            GitActionsResult.Materialised(REMOTE_SHA, GitCheckoutOutcome.UPDATED, GitLocalState.CLEAN),
            result,
            "the published commit is the one read back from the tree after materialising",
        )
        assertEquals(
            listOf("fetch", "checkout", "rev-parse"),
            effects.commands(),
            "download, materialise, read back — each exactly once and in that order",
        )
        assertEquals(selection().fetchArgv(workspace()), effects.argvs[0], "the download names the declared remote")
        assertEquals(
            selection().materialiseArgv(workspace(), REMOTE_SHA),
            effects.argvs[1],
            "the materialisation puts the declared branch at the declared commit",
        )
        assertEquals(
            listOf(30_000L, 30_000L, 30_000L),
            effects.timeouts,
            "each ordinary command runs with the standard budget",
        )
        assertEquals(1, changelog.calls.size, "the changelog is appended once, after the verification")
        assertEquals(LOCAL_SHA, changelog.calls.single().previousSha, "the range starts at the commit the tree held")
        assertEquals("HEAD", changelog.calls.single().endRef)
    }

    @Test
    fun `a failed fetch stops the update and nothing is materialised or read back`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "fetch" -> captured(stdout = "", exitCode = 128, stderr = "no route to host")
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, updated(), currentSha = LOCAL_SHA, appendChangelog = true)

        val failed = result as GitActionsResult.Failed
        assertTrue(
            failed.reason.startsWith("Fetch failed:"),
            "the reason says what stopped, built next to the fetch: ${failed.reason}",
        )
        assertTrue(
            failed.error.message!!.contains("git fetch failed"),
            "the failure is the fetch's own: ${failed.error.message}",
        )
        assertEquals(listOf("fetch"), effects.commands(), "nothing ran after the failed download")
        assertTrue(changelog.calls.isEmpty(), "no changelog is appended for a tree that was not moved")
    }

    @Test
    fun `a failed materialisation stops the update before the read-back`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "checkout" -> captured(stdout = "", exitCode = 128, stderr = "would overwrite local work")
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, updated(), currentSha = LOCAL_SHA, appendChangelog = true)

        val failed = result as GitActionsResult.Failed
        assertTrue(
            failed.reason.startsWith("Materialisation failed:"),
            "the reason says what stopped, built next to the materialisation: ${failed.reason}",
        )
        assertEquals(listOf("fetch", "checkout"), effects.commands(), "the tree was not read back after a failed move")
        assertTrue(changelog.calls.isEmpty(), "no changelog is appended for a tree that was not moved")
    }

    @Test
    fun `an update whose tree holds another commit after materialising is a failure, not a publish`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "rev-parse" -> captured(stdout = "$OTHER_SHA\n")
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, updated(), currentSha = LOCAL_SHA, appendChangelog = true)

        val failed = result as GitActionsResult.Failed
        assertTrue(
            failed.reason.contains(OTHER_SHA) && failed.reason.contains(REMOTE_SHA),
            "the reason names the commit held and the commit declared: ${failed.reason}",
        )
        assertTrue(
            failed.reason.contains("did not obtain the objects it announced"),
            "the checkout did not obtain what it announced: ${failed.reason}",
        )
        assertEquals(listOf("fetch", "checkout", "rev-parse"), effects.commands())
        assertTrue(changelog.calls.isEmpty(), "no changelog is appended over a commit that was not obtained")
    }

    @Test
    fun `an update whose commit cannot be read back is a failure, not a publish`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "rev-parse" -> captured(stdout = "", exitCode = 128)
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, updated(), currentSha = LOCAL_SHA, appendChangelog = true)

        val failed = result as GitActionsResult.Failed
        assertTrue(
            failed.reason.contains("could not be read back from the working tree"),
            "an unreadable tree cannot be published: ${failed.reason}",
        )
        assertEquals(listOf("fetch", "checkout", "rev-parse"), effects.commands())
        assertTrue(changelog.calls.isEmpty(), "no changelog is appended for a tree whose commit is unknown")
    }

    @Test
    fun `a clone runs once, creates the workspace and publishes the commit the tree holds`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "rev-parse" -> captured(stdout = "$CLONED_SHA\n")
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, cloned(), currentSha = null, appendChangelog = true)

        assertEquals(
            GitActionsResult.Materialised(CLONED_SHA, GitCheckoutOutcome.CLONED, GitLocalState.CLEAN),
            result,
            "the published commit is the one the clone left in the tree, not the one probed earlier",
        )
        assertEquals(listOf("clone", "rev-parse"), effects.commands(), "clone once, then read the tree back")
        assertEquals(selection().cloneArgv(workspace()), effects.argvs[0], "the clone names the declared remote and branch")
        assertEquals(
            listOf(60_000L, 30_000L),
            effects.timeouts,
            "the clone is allowed twice the ordinary budget; the read-back is not",
        )
        assertTrue(Files.exists(workspace()), "the workspace was created for the clone")
        assertEquals(1, changelog.calls.size, "the changelog is appended once, after the verification")
        assertEquals(null, changelog.calls.single().previousSha, "a clone has no previous commit to start from")
    }

    @Test
    fun `a failed clone stops before the read-back`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "clone" -> captured(stdout = "", exitCode = 128, stderr = "repository not found")
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, cloned(), currentSha = null, appendChangelog = true)

        val failed = result as GitActionsResult.Failed
        assertTrue(failed.reason.startsWith("Clone failed:"), "the reason says what stopped: ${failed.reason}")
        assertEquals(listOf("clone"), effects.commands(), "a tree that was not cloned is not read back")
        assertTrue(changelog.calls.isEmpty(), "no changelog is appended for a clone that never happened")
    }

    @Test
    fun `a clone whose commit cannot be read back is a failure, not a publish`() {
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "rev-parse" -> captured(stdout = "", exitCode = 128)
                else -> captured(stdout = "")
            }
        }
        val changelog = RecordingChangelog()
        val actions = GitActions(effects, changelog)

        val result = perform(actions, cloned(), currentSha = null, appendChangelog = true)

        val failed = result as GitActionsResult.Failed
        assertTrue(
            failed.reason.contains("the commit the clone materialised could not be read back"),
            "an unreadable tree cannot be published: ${failed.reason}",
        )
        assertEquals(listOf("clone", "rev-parse"), effects.commands())
        assertTrue(changelog.calls.isEmpty(), "no changelog is appended for a tree whose commit is unknown")
    }

    @Test
    fun `a refusal runs no command and travels as the typed refusal`() {
        val effects = RecordingEffects { _ -> error("a refusal must not run any command") }
        val actions = GitActions(effects, RecordingChangelog())

        val result = perform(
            actions,
            GitCheckoutDecision.Refuse(GitCheckoutRefusal.LOCAL_CHANGES, GitLocalState.MODIFIED, REMOTE_SHA),
            currentSha = LOCAL_SHA,
        )

        val failed = result as GitActionsResult.Failed
        val refused = failed.error as GitCheckoutRefused
        assertEquals(GitCheckoutRefusal.LOCAL_CHANGES, refused.reason, "the caller reads the reason, not a sentence")
        assertEquals(REMOTE_SHA, refused.declaredSha, "the refusal names the commit it did not install")
        assertEquals(GitLocalState.MODIFIED, refused.localState, "and the state the tree was found in")
        assertEquals(failed.error.message, failed.reason, "the announcement carries the refusal's own words")
        assertTrue(effects.argvs.isEmpty(), "a refusal that ran a command could have moved the tree it refused")
    }

    @Test
    fun `publishing the tree that is there runs no command`() {
        val effects = RecordingEffects { _ -> error("publishing must not run any command") }
        val actions = GitActions(effects, RecordingChangelog())

        val current = perform(
            actions,
            GitCheckoutDecision.Proceed(GitCheckoutOutcome.ALREADY_CURRENT, GitLocalState.MODIFIED, REMOTE_SHA),
            currentSha = REMOTE_SHA,
        )
        assertEquals(
            GitActionsResult.Materialised(REMOTE_SHA, GitCheckoutOutcome.ALREADY_CURRENT, GitLocalState.MODIFIED),
            current,
            "the commit and the state are the ones the tree was found with",
        )

        val local = perform(
            actions,
            GitCheckoutDecision.Proceed(GitCheckoutOutcome.LOCAL_ONLY, GitLocalState.CLEAN, null),
            currentSha = LOCAL_SHA,
        )
        assertEquals(
            GitActionsResult.Materialised(LOCAL_SHA, GitCheckoutOutcome.LOCAL_ONLY, GitLocalState.CLEAN),
            local,
            "an unpolled checkout publishes the local commit as the local state it is",
        )
        assertTrue(effects.argvs.isEmpty(), "leaving the tree alone runs nothing against it")
    }

    @Test
    fun `publishing a tree that holds no commit is unpublishable and runs nothing`() {
        val effects = RecordingEffects { _ -> error("an unpublishable tree must not run any command") }
        val actions = GitActions(effects, RecordingChangelog())

        val result = perform(
            actions,
            GitCheckoutDecision.Proceed(GitCheckoutOutcome.ALREADY_CURRENT, GitLocalState.CLEAN, REMOTE_SHA),
            currentSha = null,
        )

        val unpublishable = result as GitActionsResult.Unpublishable
        assertTrue(
            unpublishable.error.message!!.contains("holds no commit to publish"),
            "there was nothing to publish: ${unpublishable.error.message}",
        )
        assertTrue(effects.argvs.isEmpty())
    }

    @Test
    fun `moving a tree to a commit nobody declared is unpublishable and runs nothing`() {
        val effects = RecordingEffects { _ -> error("an undeclared move must not run any command") }
        val actions = GitActions(effects, RecordingChangelog())

        val result = perform(
            actions,
            GitCheckoutDecision.Proceed(GitCheckoutOutcome.UPDATED, GitLocalState.CLEAN, null),
            currentSha = LOCAL_SHA,
        )

        val unpublishable = result as GitActionsResult.Unpublishable
        assertTrue(
            unpublishable.error.message!!.contains("declared no commit to move it to"),
            "no commit was declared to move to: ${unpublishable.error.message}",
        )
        assertTrue(effects.argvs.isEmpty(), "nothing is downloaded for a move that cannot happen")
    }

    @Test
    fun `the head read trims, and an empty or failed answer holds no commit`() {
        var responder: (List<String>) -> CapturedRun = { captured(stdout = "  $REMOTE_SHA \n") }
        val actions = GitActions(RecordingEffects { args -> responder(args) }, RecordingChangelog())

        assertEquals(REMOTE_SHA, actions.headSha(workspace(), emptyMap()), "the answer is trimmed to the commit id")

        responder = { captured(stdout = "\n") }
        assertEquals(null, actions.headSha(workspace(), emptyMap()), "an empty answer is the absence of a commit")

        responder = { captured(stdout = "", exitCode = 128) }
        assertEquals(null, actions.headSha(workspace(), emptyMap()), "a failed read holds no readable commit")

        responder = { throw IllegalStateException("no process") }
        assertEquals(null, actions.headSha(workspace(), emptyMap()), "a throwing read holds no readable commit")
    }

    @Test
    fun `a transcript refusal while reading the head travels instead of reading as no commit`() {
        val refusal = GitTranscriptRefused(
            ProcessOutputRefusal.WriteFailed(
                detail = "the destination refused the bytes",
                cause = IllegalStateException("the sink is closed"),
            ),
        )
        val actions = GitActions(RecordingEffects { throw refusal }, RecordingChangelog())

        assertThrows(GitTranscriptRefused::class.java) {
            actions.headSha(workspace(), emptyMap())
        }
    }

    @Test
    fun `the consumer receives the fetch failure unchanged and materialises nothing`() {
        val git = FakeGit(remote = REMOTE_SHA, head = LOCAL_SHA)
        val sink = RecordingSink()
        val executor = GitCheckoutFixtures.executor(git, temp)
        val effects = RecordingEffects { args ->
            when (commandOf(args)) {
                "rev-parse" -> captured(stdout = "$LOCAL_SHA\n")
                "fetch" -> captured(stdout = "", exitCode = 128, stderr = "no route to host")
                else -> captured(stdout = "")
            }
        }
        executor.gitActions = GitActions(effects, RecordingChangelog())
        GitCheckoutFixtures.existingCheckout(workspace())

        val result = executor.execute(
            GitCheckoutFixtures.request(workspace(), poll = true).copy(eventSink = sink),
        )

        assertTrue(result.isFailure, "a failed download cannot publish a checkout")
        assertTrue(
            result.exceptionOrNull()!!.message!!.contains("git fetch failed"),
            "the failure reaches the caller as the fetch produced it: ${result.exceptionOrNull()!!.message}",
        )
        assertFalse(
            result.exceptionOrNull() is GitCheckoutRefused,
            "a download failure is not a refusal of the tree",
        )
        assertEquals(
            listOf("rev-parse", "fetch"),
            effects.commands(),
            "the head was read for the decision and the download ran once; nothing materialised after it",
        )
        val failures = sink.events.filterIsInstance<GitCheckoutFailed>()
        assertEquals(1, failures.size, "the failed checkout is announced exactly once")
        assertTrue(
            failures.single().reason.startsWith("Fetch failed:"),
            "the announcement carries the fetch's reason: ${failures.single().reason}",
        )
        assertEquals(128, failures.single().exitCode)
    }

    @Test
    fun `the real wiring clones and updates exactly once and reads the tree back`() {
        val cloneGit = FakeGit(remote = REMOTE_SHA, head = CLONED_SHA)
        val cloneExecutor = GitCheckoutFixtures.executor(cloneGit, temp.resolve("clone-run"))

        val cloned = cloneExecutor.execute(GitCheckoutFixtures.request(workspace(), poll = true))

        assertTrue(cloned.isSuccess, "the clone failed: ${cloned.exceptionOrNull()?.message}")
        assertEquals(CLONED_SHA, cloned.getOrNull()!!.sha, "the published commit is the one the tree holds")
        assertEquals(GitCheckoutOutcome.CLONED, cloned.getOrNull()!!.outcome)
        assertEquals(1, cloneGit.argvs.count { commandOf(it) == "clone" }, "the clone ran exactly once")
        assertEquals(0, cloneGit.argvs.count { commandOf(it) == "fetch" }, "a clone downloads nothing else")
        assertEquals(1, cloneGit.argvs.count { commandOf(it) == "rev-parse" }, "the cloned tree was read back once")

        val updateGit = FakeGit(remote = REMOTE_SHA, head = LOCAL_SHA)
        val updateExecutor = GitCheckoutFixtures.executor(updateGit, temp.resolve("update-run"))
        GitCheckoutFixtures.existingCheckout(workspace())

        val updated = updateExecutor.execute(GitCheckoutFixtures.request(workspace(), poll = true))

        assertTrue(updated.isSuccess, "the update failed: ${updated.exceptionOrNull()?.message}")
        assertEquals(REMOTE_SHA, updated.getOrNull()!!.sha, "the published commit is the declared one, read back")
        assertEquals(GitCheckoutOutcome.UPDATED, updated.getOrNull()!!.outcome)
        assertEquals(1, updateGit.argvs.count { commandOf(it) == "fetch" }, "the download ran exactly once")
        assertEquals(1, updateGit.argvs.count { commandOf(it) == "checkout" }, "the materialisation ran exactly once")
        assertEquals(0, updateGit.argvs.count { commandOf(it) == "clone" }, "an update never clones")
        assertEquals(
            2,
            updateGit.argvs.count { commandOf(it) == "rev-parse" },
            "the head was read for the decision and read back once after the materialisation",
        )
    }

    /** Carries out [decision] with the facts every test here shares. */
    private fun perform(
        actions: GitActions,
        decision: GitCheckoutDecision,
        currentSha: String?,
        appendChangelog: Boolean = false,
    ): GitActionsResult = actions.perform(
        decision = decision,
        workspace = workspace(),
        selection = selection(),
        env = emptyMap(),
        currentSha = currentSha,
        appendChangelog = appendChangelog,
        changelogFile = changelogFile(),
        transcript = null,
    )

    private fun updated(): GitCheckoutDecision.Proceed =
        GitCheckoutDecision.Proceed(GitCheckoutOutcome.UPDATED, GitLocalState.CLEAN, REMOTE_SHA)

    private fun cloned(): GitCheckoutDecision.Proceed =
        GitCheckoutDecision.Proceed(GitCheckoutOutcome.CLONED, GitLocalState.CLEAN, REMOTE_SHA)

    private fun workspace(): Path = temp.resolve("workspace")

    private fun changelogFile(): Path = workspace().resolve("changelog.txt")

    private fun selection(): GitRemoteSelection = GitRemoteSelection(URL, "main")

    /** A git port that records every call and answers through [responder]. */
    private class RecordingEffects(
        private val responder: (List<String>) -> CapturedRun,
    ) : GitEffectPort {
        val argvs = mutableListOf<List<String>>()
        val timeouts = mutableListOf<Long>()

        override fun run(args: List<String>, env: Map<String, String>, timeoutMs: Long): CapturedRun {
            argvs.add(args)
            timeouts.add(timeoutMs)
            return responder(args)
        }

        fun commands(): List<String> = argvs.map { commandOf(it) }
    }

    /** A changelog port that records every append and writes nothing. */
    private class RecordingChangelog : GitChangelogPort {
        data class Call(
            val targetDir: Path,
            val changelogFile: Path,
            val previousSha: String?,
            val endRef: String,
        )

        val calls = mutableListOf<Call>()

        override fun append(
            targetDir: Path,
            changelogFile: Path,
            previousSha: String?,
            endRef: String,
            transcript: GitTranscript?,
        ): Result<Unit> {
            calls.add(Call(targetDir, changelogFile, previousSha, endRef))
            return Result.success(Unit)
        }
    }

    /** A sink that keeps every event the checkout publishes, in order. */
    private class RecordingSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private companion object {
        const val URL = GitCheckoutFixtures.URL

        /** The commit the remote announced. */
        const val REMOTE_SHA = GitCheckoutFixtures.REMOTE_SHA

        /** The commit the local working tree held before the checkout. */
        const val LOCAL_SHA = GitCheckoutFixtures.LOCAL_SHA

        /** The commit the materialisation left the tree on, when it is not the requested one. */
        const val OTHER_SHA = GitCheckoutFixtures.OTHER_SHA

        /** The commit the clone left the tree on: the remote moved between the probe and it. */
        const val CLONED_SHA = GitCheckoutFixtures.CLONED_SHA

        fun captured(stdout: String, exitCode: Int = 0, stderr: String = ""): CapturedRun = CapturedRun(
            exitCode = exitCode,
            timedOut = false,
            cancelled = false,
            stdout = stdout,
            stderr = stderr,
        )

        /** The git subcommand of an argv, with the `-C <dir>` prefix skipped. */
        fun commandOf(argv: List<String>): String {
            var i = 1
            while (i < argv.size) {
                val token = argv[i]
                if (token == "-C") {
                    i += 2
                    continue
                }
                return token
            }
            return ""
        }
    }
}
