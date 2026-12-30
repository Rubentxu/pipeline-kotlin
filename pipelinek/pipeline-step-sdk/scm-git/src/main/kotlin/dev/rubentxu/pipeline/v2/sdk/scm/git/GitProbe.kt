package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.CapturedRun
import java.nio.file.Files
import java.nio.file.Path

/**
 * What the remote answered, said as three different facts and never as one.
 *
 * **Why three cases.** "The remote was not asked", "the remote declared this
 * commit" and "the remote was asked and did not answer" are three facts a
 * reader must never have to tell apart by guessing: the first is a checkout
 * that honoured the request not to poll, the second is the commit the
 * checkout installs or finds installed, and the third is a checkout that
 * FAILED. Collapsing the third into either of the other two is the defect
 * this type exists to prevent: a remote that could not be reached, or that
 * refused the credentials, or that declared no such branch, is not a
 * checkout that found nothing to declare — and a missing answer is never
 * read as a missing branch either. The failure travels as the [Throwable]
 * the remote port produced, so the caller classifies it by type instead of
 * by reading a sentence.
 */
internal sealed interface GitRemoteFact {

    /** The remote was not asked: the run declared that it must not be polled. */
    data object NotConsulted : GitRemoteFact

    /** The remote was asked and declared this commit for the declared branch. */
    data class Declared(val sha: String) : GitRemoteFact

    /** The remote was asked and did not answer with a commit. */
    data class Failed(val error: Throwable) : GitRemoteFact
}

/**
 * The facts the checkout decision is taken with: the tree that is already
 * there and the remote the run declared, read before anything is executed.
 *
 * **Why the probe stops at facts.** Reading the tree and asking the remote
 * are observations; deciding what to do with them and publishing events
 * about them are effects, and they stay with the executor that owns the
 * process, the credentials and the event sink. A state that carried an
 * executor, a sink or a credential would impose the adapter on every
 * reader of the facts — including the decision, which is pure.
 *
 * **What a remote failure leaves unread.** When the remote does not answer,
 * the tracked state of the tree is not read: the checkout stops at the
 * failure, and reading the tree first would run a command whose answer
 * nobody is going to act on. The state then says [GitLocalState.UNKNOWN] —
 * not read, not clean — and the caller never acts on it, because a remote
 * failure ends the checkout before any decision is taken.
 *
 * @param treeExists whether the workspace already holds a checkout.
 * @param localState the state of the tracked content of the tree that is
 *   there, or [GitLocalState.CLEAN] when there is no tree to read.
 * @param remote what the remote answered, as a [GitRemoteFact].
 */
internal data class RepositoryState(
    val treeExists: Boolean,
    val localState: GitLocalState,
    val remote: GitRemoteFact,
)

/**
 * The narrowest port that asks the remote for the head of the declared
 * branch.
 *
 * The executor's poll already answers in exactly this shape — the selection
 * it is asked about and a [Result] carrying the declared commit or the
 * failure that stopped it — so the probe depends on the question, not on
 * the executor that runs `git ls-remote` behind it. A failure is a value,
 * never a throw: an exception escaping this port would reach the caller as
 * a crash of the checkout instead of as the typed remote failure it is.
 */
internal fun interface GitRemoteHeadPort {

    /** The commit the remote declares for [selection], or the failure that stopped it. */
    fun head(selection: GitRemoteSelection): Result<String>
}

/**
 * The narrowest port that runs one git command and captures its output.
 *
 * The executor keeps owning the process — the guard over the argv, the
 * durable runtime, the transcript — and lends this port to the probe, which
 * owns only what the answer MEANS: which argv reads the tree, and how a
 * captured answer becomes a fact. A [GitTranscriptRefused] escaping this
 * port is not an answer either: it says the run lost the record of what git
 * printed, and the probe lets it travel instead of calling the tree clean.
 */
internal fun interface GitCommandPort {

    /** Runs [args] with [env] and returns what the command printed. */
    fun run(args: List<String>, env: Map<String, String>): CapturedRun
}

/**
 * Reads the facts a checkout is decided with: the worktree that is already
 * there and the origin the run declared.
 *
 * **Why the reading lives here and the deciding elsewhere.** The decision
 * needs facts it cannot read without asking git, and the asking is process
 * work with credentials attached. Concentrating the asking in one place
 * means the executor asks once, in one order — remote first, because a
 * remote that does not answer ends the checkout before the tree is read —
 * and the decision stays a pure function of the facts it is handed.
 *
 * **The order is part of the contract.** A remote failure is established
 * before the tree is read, so a checkout that fails on the remote has run
 * no command against the tree: nothing was downloaded for a tree it was
 * not going to move, and the failure says the remote stopped it.
 */
internal class GitProbe(
    private val remoteHead: GitRemoteHeadPort,
    private val command: GitCommandPort,
) {

    /**
     * The state of the worktree and of the declared origin, read in the
     * order the checkout has always read them: the remote first.
     *
     * @param workspace the directory the checkout writes to; the tree whose
     *   tracked state is read when one is already there.
     * @param gitDir the `.git` of [workspace]: its presence says a checkout
     *   is already there, without asking git anything.
     * @param env the environment git runs with, credentials included. It is
     *   lent by the executor that built it and used only to run the status.
     * @param pollRequested whether the run asked for the remote to be
     *   consulted. When false the remote port is not invoked at all: a
     *   checkout told not to ask does not ask.
     * @param selection the remote and ref to ask about.
     */
    fun probe(
        workspace: Path,
        gitDir: Path,
        env: Map<String, String>,
        pollRequested: Boolean,
        selection: GitRemoteSelection,
    ): RepositoryState {
        val remote = probeRemote(pollRequested, selection)
        val treeExists = Files.exists(gitDir)
        if (remote is GitRemoteFact.Failed) {
            // The checkout stops here, before the decision: the tree is not
            // read, because no command against it is going to be acted on.
            // UNKNOWN says "not read" — a clean tree here would be a fact
            // nobody established.
            return RepositoryState(treeExists = treeExists, localState = GitLocalState.UNKNOWN, remote = remote)
        }
        val localState = if (treeExists) readLocalState(workspace, env) else GitLocalState.CLEAN
        return RepositoryState(treeExists = treeExists, localState = localState, remote = remote)
    }

    /**
     * What the remote answered, or that it was not asked.
     *
     * A port that answers without a commit and without a failure is a remote
     * that did not answer the question it was asked: the failure is named
     * here, next to the asking, instead of being left for the caller to
     * guess at.
     */
    private fun probeRemote(pollRequested: Boolean, selection: GitRemoteSelection): GitRemoteFact {
        if (!pollRequested) {
            return GitRemoteFact.NotConsulted
        }
        val probe = remoteHead.head(selection)
        val remoteSha = probe.getOrNull()
        return if (remoteSha == null) {
            val error = probe.exceptionOrNull()
                ?: IllegalStateException("git ls-remote did not answer the question it was asked")
            GitRemoteFact.Failed(error)
        } else {
            GitRemoteFact.Declared(remoteSha)
        }
    }

    /**
     * The state of the tracked content of the tree the checkout found.
     *
     * The tree is asked, and the answer is a fact the decision needs: a tree
     * that carries changes this run did not make is not moved. A status the
     * checkout could NOT read is [GitLocalState.UNKNOWN] and not a clean
     * tree: the checkout does not read an unreadable tree as a clean one,
     * and a tree it could not inspect is not moved either.
     */
    private fun readLocalState(workspace: Path, env: Map<String, String>): GitLocalState {
        return try {
            val captured = command.run(GitLocalState.statusArgv(workspace), env)
            if (!captured.succeeded) {
                GitLocalState.UNKNOWN
            } else {
                GitLocalState.stateOf(captured.stdout)
            }
        } catch (refused: GitTranscriptRefused) {
            // A refusal is not "the tree is clean": the run lost the record of
            // what git printed, and a clean tree here would be a fact nobody
            // established. The refusal travels instead.
            throw refused
        } catch (e: Exception) {
            GitLocalState.UNKNOWN
        }
    }
}
