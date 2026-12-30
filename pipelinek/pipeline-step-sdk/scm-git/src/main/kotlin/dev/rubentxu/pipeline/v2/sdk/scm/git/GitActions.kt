package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.CapturedRun
import java.nio.file.Files
import java.nio.file.Path

/**
 * What carrying out a [GitCheckoutDecision] left behind, said as three facts.
 *
 * **Why three cases.** "The tree now holds this commit", "the effect failed
 * and stopped here" and "there is nothing to publish" are three facts a
 * reader must never have to tell apart by guessing. The first is published
 * as the checkout's result; the second is announced as a failure with the
 * reason the effect itself produced; the third is a checkout whose own
 * guards found nothing to act on, and which therefore has no failure to
 * announce — only a failure to return. Collapsing the third into the
 * second would publish an announcement for a checkout that never ran a
 * command, and collapsing the second into the third would swallow the
 * reason a download or a materialisation stopped.
 *
 * **The failure travels with its reason.** A [Failed] carries the
 * [Throwable] the effect produced, so the caller classifies it by type,
 * and the reason string built next to that effect, so the announcement
 * says what stopped. The reason is not scrubbed here: scrubbing is the
 * publication's work, done by [CheckoutEvents] where the announcement is
 * built, and a reason that travelled already scrubbed would have been
 * scrubbed with a registry chosen before the run's own was known.
 */
internal sealed interface GitActionsResult {

    /** The effect ran and the tree holds [sha], read back after it ran. */
    data class Materialised(
        /** The commit the working tree holds, read back from the tree itself. */
        val sha: String,
        /** What the checkout did with the workspace. */
        val outcome: GitCheckoutOutcome,
        /** The state of the tracked content the decision carried. */
        val localState: GitLocalState,
    ) : GitActionsResult

    /**
     * The effect failed and the checkout stopped at it.
     *
     * @param error the failure the effect produced, carried so the caller
     *   classifies it by type and identity instead of by reading a sentence.
     * @param reason what stopped, in the words built next to the effect.
     *   Unscrubbed: [CheckoutEvents] scrubs it where it is published.
     */
    data class Failed(val error: Throwable, val reason: String) : GitActionsResult

    /**
     * The decision named nothing to publish, so nothing ran.
     *
     * The guards that produce this case — publishing a tree that holds no
     * commit, moving a tree to a commit nobody declared — are facts about
     * the checkout's own inputs, established before any command. There is
     * no effect to announce, so the caller returns [error] without one.
     */
    data class Unpublishable(val error: Throwable) : GitActionsResult
}

/**
 * The narrowest port that runs one git command with its own time budget.
 *
 * The executor keeps owning the process — the guard over the argv, the
 * durable runtime, the transcript — and lends this port to the actions,
 * which own only what the answer means: which argv downloads, which one
 * materialises, and that a clone is allowed twice the time a fetch is.
 * The budget travels with the call because it is part of what the effect
 * is: a clone that timed out at a fetch's budget would be a different
 * checkout than the one that was asked for.
 */
internal fun interface GitEffectPort {

    /** Runs [args] with [env] for at most [timeoutMs] and returns what it printed. */
    fun run(args: List<String>, env: Map<String, String>, timeoutMs: Long): CapturedRun
}

/**
 * The narrowest port that appends to the changelog of a materialised tree.
 *
 * The writer stays owned by the executor that closes it; the actions ask
 * for the append through this port and ignore its [Result], exactly as
 * they ignored the writer's before: a changelog that could not be written
 * does not unmake a tree that was materialised and verified, while a
 * [GitTranscriptRefused] escaping the port still travels, because the run
 * lost the record of what git printed and that loss is not a warning.
 */
internal fun interface GitChangelogPort {

    /** Appends the range ending at [endRef] to [changelogFile]. */
    fun append(
        targetDir: Path,
        changelogFile: Path,
        previousSha: String?,
        endRef: String,
        transcript: GitTranscript?,
    ): Result<Unit>
}

/**
 * Carries out the decision the checkout made about the tree it found.
 *
 * **Why the carrying-out lives here and the publishing elsewhere.** The
 * decision is a pure function of facts; carrying it out is git effects
 * with credentials attached, in an order that is part of the contract:
 * download once, materialise once, then read the tree back and publish
 * only what the tree holds. Concentrating that sequence in one place
 * means the executor asks once, and the asking cannot drift into asking
 * twice — a second clone, or a materialisation after a failed fetch,
 * would each leave a tree nobody verified. Publishing stays elsewhere
 * for the same reason the reading stayed with the probe's caller: the
 * single duration and the public result belong to the executor that owns
 * the clocks, an action that carried a clock would impose the adapter on
 * every reader of its result, and the events themselves — scrubbed where
 * they are published — are the work of [CheckoutEvents].
 *
 * **The failure is translated next to the effect.** Each command that
 * stops becomes the [GitActionsResult.Failed] carrying that command's own
 * failure and reason, built where the command ran. Nothing downstream
 * re-reads a sentence to decide what failed, and a failure that stopped
 * the download is never followed by the materialisation it would have
 * fed.
 *
 * **A refusal runs nothing.** A [GitCheckoutDecision.Refuse] becomes a
 * typed [GitCheckoutRefused] failure without a single command: the tree
 * the run found is still the tree the run left, and the refusal arrives
 * before the fetch and before the checkout, as it always did.
 *
 * @param effects the port that runs git commands, lent by the executor
 *   that owns the process, the guard and the transcript.
 * @param changelog the port that appends to the changelog, lent by the
 *   executor that owns the writer and closes it.
 */
internal class GitActions(
    private val effects: GitEffectPort,
    private val changelog: GitChangelogPort,
) {

    /**
     * The commit the tree at [workspace] holds, or null when it holds none
     * that can be read.
     *
     * An EMPTY answer is not a commit id: it is the absence of one, and
     * publishing it would announce a commit that does not exist. A command
     * that failed, or that threw, likewise says the tree holds nothing
     * readable — with one exception: a [GitTranscriptRefused] is not "the
     * command said nothing", because the run lost the record of what git
     * printed, and a null here would read like an absent commit. The
     * refusal travels instead.
     *
     * @param workspace the directory whose HEAD is read.
     * @param env the environment git runs with, credentials included.
     */
    fun headSha(workspace: Path, env: Map<String, String>): String? {
        return try {
            val args = listOf("git", "-C", workspace.toString(), "rev-parse", "HEAD")
            val captured = effects.run(args, env, STANDARD_TIMEOUT_MS)
            if (captured.succeeded) captured.stdout.trim().ifEmpty { null } else null
        } catch (refused: GitTranscriptRefused) {
            throw refused
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Carries out [decision] on the tree at [workspace] and says what happened.
     *
     * Each proceeding outcome runs its effect at most once and verifies it
     * by reading the tree back before anything is published downstream:
     * the published commit is always the one the tree holds, never the one
     * a remote announced or a command was asked for.
     *
     * @param decision what the checkout decided about the tree it found.
     * @param workspace the authorised directory the checkout writes to.
     * @param selection the remote and ref every command names.
     * @param env the environment git runs with, credentials included. It is
     *   lent by the executor that built it and used only to run commands.
     * @param currentSha the commit the tree held when the decision was
     *   taken, or null when it held none.
     * @param appendChangelog whether the run asked for the changelog to be
     *   appended after a successful materialisation.
     * @param changelogFile the file the changelog is appended to.
     * @param transcript the host's transcript destination, lent by its
     *   owner and used only so the changelog's `git log` is published to
     *   the same place every other command's output is.
     */
    fun perform(
        decision: GitCheckoutDecision,
        workspace: Path,
        selection: GitRemoteSelection,
        env: Map<String, String>,
        currentSha: String?,
        appendChangelog: Boolean,
        changelogFile: Path,
        transcript: GitTranscript?,
    ): GitActionsResult = when (decision) {
        is GitCheckoutDecision.Refuse -> refuse(decision)
        is GitCheckoutDecision.Proceed -> when (decision.outcome) {
            GitCheckoutOutcome.CLONED -> clone(workspace, selection, env, appendChangelog, changelogFile, transcript)
            GitCheckoutOutcome.UPDATED -> update(
                workspace, selection, env, decision, currentSha, appendChangelog, changelogFile, transcript,
            )
            GitCheckoutOutcome.ALREADY_CURRENT, GitCheckoutOutcome.LOCAL_ONLY -> publish(currentSha, decision)
        }
    }

    /**
     * The tree the checkout found, published without moving it.
     *
     * The commit published is the one the tree holds and the state
     * published is the state the tree is in: a tree that already holds the
     * declared commit and still carries changes is not a clean checkout,
     * and the result says so instead of letting the reader assume it. A
     * tree that holds no commit has nothing to publish, and that absence
     * is established before any command runs.
     */
    private fun publish(currentSha: String?, decision: GitCheckoutDecision.Proceed): GitActionsResult {
        if (currentSha == null) {
            return GitActionsResult.Unpublishable(
                IllegalStateException(
                    "scm-git.checkout: the checkout decided to publish the tree it found, " +
                        "but the tree holds no commit to publish",
                ),
            )
        }
        return GitActionsResult.Materialised(currentSha, decision.outcome, decision.localState)
    }

    /**
     * Refuses to act on the tree the checkout found, and says why.
     *
     * The refusal travels as a TYPED failure: the caller reads the reason,
     * not a sentence. Nothing was destroyed and nothing was moved — no
     * command ran to produce this result.
     */
    private fun refuse(decision: GitCheckoutDecision.Refuse): GitActionsResult {
        val failure = GitCheckoutRefused(
            reason = decision.reason,
            declaredSha = decision.declaredSha,
            localState = decision.localState,
        )
        val reason = failure.message ?: "scm-git.checkout: the checkout refused to move the working tree"
        return GitActionsResult.Failed(failure, reason)
    }

    /**
     * Moves the tree to the commit the run declared.
     *
     * The tree reaches this function only when its tracked content IS its
     * commit: a tree that carries work this run did not make is refused by
     * the decision before it gets here. The command that moves it cannot
     * overwrite a local change either, so a state read wrongly cannot turn
     * into a destroyed tree. The download and the materialisation each
     * run once, and the commit read back afterwards must be the declared
     * one: a tree holding anything else means the announced objects were
     * never obtained, and the checkout stops there instead of publishing
     * a commit it did not materialise.
     */
    private fun update(
        workspace: Path,
        selection: GitRemoteSelection,
        env: Map<String, String>,
        decision: GitCheckoutDecision.Proceed,
        currentSha: String?,
        appendChangelog: Boolean,
        changelogFile: Path,
        transcript: GitTranscript?,
    ): GitActionsResult {
        val declaredSha = decision.declaredSha ?: return GitActionsResult.Unpublishable(
            IllegalStateException(
                "scm-git.checkout: the checkout decided to move the working tree, but the run " +
                    "declared no commit to move it to",
            ),
        )

        // The remote declared a commit the tree does not hold: download it FROM
        // THE DECLARED REMOTE and materialise it ON THE DECLARED BRANCH.
        val fetchResult = gitFetch(workspace, selection, env)
        if (fetchResult.isFailure) {
            val error = fetchResult.exceptionOrNull() ?: IllegalStateException("Fetch failed")
            return GitActionsResult.Failed(error, "Fetch failed: ${fetchResult.exceptionOrNull()?.message}")
        }

        val materialiseResult = gitMaterialise(workspace, selection, declaredSha, env)
        if (materialiseResult.isFailure) {
            val error = materialiseResult.exceptionOrNull() ?: IllegalStateException("Materialisation failed")
            return GitActionsResult.Failed(
                error,
                "Materialisation failed: ${materialiseResult.exceptionOrNull()?.message}",
            )
        }

        // The published SHA is the commit the TREE holds, read back after the
        // materialisation. The probed SHA is what the remote HAD when it was
        // asked; the state of the checkout is what the tree has now.
        val materialisedSha = headSha(workspace, env)
        if (materialisedSha == null) {
            val message = "scm-git.checkout: the commit the checkout materialised could not " +
                "be read back from the working tree, so the checkout cannot say what state " +
                "it left"
            return GitActionsResult.Failed(IllegalStateException(message), message)
        }
        if (materialisedSha != declaredSha) {
            val message = "scm-git.checkout: the working tree holds $materialisedSha after the " +
                "checkout materialised the commit the remote declared ($declaredSha): the " +
                "checkout did not obtain the objects it announced"
            return GitActionsResult.Failed(IllegalStateException(message), message)
        }

        if (appendChangelog) {
            changelog.append(workspace, changelogFile, currentSha, "HEAD", transcript)
        }

        return GitActionsResult.Materialised(materialisedSha, GitCheckoutOutcome.UPDATED, decision.localState)
    }

    /**
     * Materialises a checkout that is not there yet.
     *
     * The clone runs once, and the SHA published is the one the TREE holds,
     * read back afterwards. The probed SHA is NOT a fallback: it is the
     * commit the remote had when it was asked, and publishing it when the
     * tree cannot be read would publish a commit nobody materialised. The
     * tree a clone leaves behind is clean by construction: nothing was
     * there to carry over.
     */
    private fun clone(
        workspace: Path,
        selection: GitRemoteSelection,
        env: Map<String, String>,
        appendChangelog: Boolean,
        changelogFile: Path,
        transcript: GitTranscript?,
    ): GitActionsResult {
        Files.createDirectories(workspace)
        val cloneResult = gitClone(selection, workspace, env)
        if (cloneResult.isFailure) {
            val error = cloneResult.exceptionOrNull() ?: IllegalStateException("Clone failed")
            return GitActionsResult.Failed(error, "Clone failed: ${cloneResult.exceptionOrNull()?.message}")
        }

        val sha = headSha(workspace, env)
        if (sha == null) {
            val message = "scm-git.checkout: the commit the clone materialised could not be read " +
                "back from the working tree, so the checkout cannot say what state it left"
            return GitActionsResult.Failed(IllegalStateException(message), message)
        }

        if (appendChangelog) {
            changelog.append(workspace, changelogFile, null, "HEAD", transcript)
        }

        return GitActionsResult.Materialised(sha, GitCheckoutOutcome.CLONED, GitLocalState.CLEAN)
    }

    /**
     * Downloads the declared branch FROM THE DECLARED REMOTE.
     *
     * The remote is named in the argv: a `git fetch` without a remote asks the
     * repository for its own `origin`, and the checkout would then download from
     * a remote the run never declared — and reset to a commit that remote may
     * not have.
     */
    private fun gitFetch(
        workspace: Path,
        selection: GitRemoteSelection,
        env: Map<String, String>,
    ): Result<Unit> {
        return try {
            val args = selection.fetchArgv(workspace)
            val captured = effects.run(args, env, STANDARD_TIMEOUT_MS)
            if (captured.succeeded) Result.success(Unit)
            else Result.failure(IllegalStateException("git fetch failed${captured.stderr.prependIndent()}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Puts the DECLARED branch at [sha].
     *
     * The branch is named in the argv because `git reset --hard <sha>` moves the
     * branch the checkout HAPPENS to be on: a workspace on `feature` would have
     * `feature` rewritten to the remote's commit while the declared branch never
     * materialised.
     */
    private fun gitMaterialise(
        workspace: Path,
        selection: GitRemoteSelection,
        sha: String,
        env: Map<String, String>,
    ): Result<Unit> {
        return try {
            val args = selection.materialiseArgv(workspace, sha)
            val captured = effects.run(args, env, STANDARD_TIMEOUT_MS)
            if (captured.succeeded) Result.success(Unit)
            else Result.failure(IllegalStateException("git checkout failed${captured.stderr.prependIndent()}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun gitClone(
        selection: GitRemoteSelection,
        workspace: Path,
        env: Map<String, String>,
    ): Result<Unit> {
        return try {
            // `--` before the positionals: git stops reading options there, so a remote
            // or a branch that looks like an option is a VALUE and never an instruction.
            // The remote is refused earlier, so this is the second line of the same
            // defence, not the only one.
            val args = selection.cloneArgv(workspace)
            val captured = effects.run(args, env, CLONE_TIMEOUT_MS)
            if (captured.succeeded) Result.success(Unit)
            else Result.failure(IllegalStateException("git clone failed${captured.stderr.prependIndent()}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {

        /** The time budget of one ordinary git command, in milliseconds. */
        internal const val STANDARD_TIMEOUT_MS = 30_000L

        /** The time budget of the clone, which downloads the whole tree. */
        internal const val CLONE_TIMEOUT_MS = 60_000L
    }
}

