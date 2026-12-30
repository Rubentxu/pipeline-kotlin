package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import java.nio.file.Path

/**
 * Which sessions a service serves, as the valid cases only.
 *
 * The two opt-ins are not independent once the service is composed: a service that serves the
 * credential sessions is sealed, and a sealed run asks its controller for the tools of its
 * environments exactly as it asks for the tools it pins at the top level, so the tool sessions
 * are served with the credential ones. Naming the three reachable cases keeps an impossible
 * combination —credential sessions served while the tool sessions are closed— out of the words
 * the service prints about itself: the printed boundary follows the composition, never a flag
 * nobody composed.
 */
internal enum class ServeSessionModes(
    /** Whether every credential of every run comes from the controller of its session. */
    val credentialSessionsServed: Boolean,

    /** Whether a run may name a tool provider and ask its controller for the tools. */
    val toolSessionsServed: Boolean,
) {
    /** Neither session is served: the local credential store and the local installations are the only sources. */
    LocalStore(credentialSessionsServed = false, toolSessionsServed = false),

    /** The tool sessions are served, and the credential sessions are not. */
    ToolSessions(credentialSessionsServed = false, toolSessionsServed = true),

    /** The credential sessions are served, and the tool sessions are served with them. */
    CredentialSessions(credentialSessionsServed = true, toolSessionsServed = true),
    ;

    internal companion object {

        /**
         * The mode the two opt-ins name, once the sealed rule is applied.
         *
         * Asking for the credential sessions asks for the tool sessions too, because the
         * composition serves them together: the mode is the composition, and not the flags
         * read one by one.
         */
        fun of(credentialSessions: Boolean, toolSessions: Boolean): ServeSessionModes = when {
            credentialSessions -> CredentialSessions
            toolSessions -> ToolSessions
            else -> LocalStore
        }
    }
}

/**
 * The words the `serve` verb prints, from facts already read.
 *
 * Every function here only receives a result somebody else produced —an error, a profile, a
 * declaration, a lane, a failed closing— and returns the lines that say it. Nothing is read,
 * opened or printed here: no socket, no store, no file. The caller writes the lines to the
 * stream it owns and turns an error into its exit, so the codes and categories stay with the
 * taxonomy that declares them and the messages carry only sanitized facts.
 */
internal object ServeMessages {

    /**
     * Why the service does not start: the refusal lines of [error] under this verb, then the usage.
     *
     * The words come from the error's own exit case, so a refusal rendered here and the exit
     * the caller derives from the same error cannot disagree. Turning the error into that exit
     * stays with the caller.
     */
    fun refusalLines(error: CliError): List<String> = error.refusalLines("serve") + SERVE_USAGE

    /**
     * The boundary the service declares, printed when it starts.
     *
     * ## Why this is printed at all
     *
     * Because a boundary nobody reads is a boundary nobody knows, and the operator is the one
     * who has to know: a service that answers questions over a socket has to say what it takes
     * to be one of its clients. The words are the SAME promise the profile makes in the code,
     * written out where the operator sees them.
     *
     * ## What the `trusted-local` promise says
     *
     * That the boundary is the FILE SYSTEM: the socket is `rw-------` in a directory that
     * grants nothing to the group or to others, so any process of the same user may open it,
     * and the token that guards the questions is in a file that any of those processes may
     * read. The token separates IDENTITIES THE OPERATOR NAMES —a client that presents it from
     * a client that does not— and it does not separate two processes of the same user. The JVM
     * does not expose the credentials of the peer of a Unix socket, so nothing in this build can.
     *
     * ## What the `private-auth` promise says
     *
     * That the authorization is NOT on the disk: it was read from the standard input and the
     * service wrote it nowhere, so there is no file for a process of the same user to read. It
     * does not isolate processes either: a process of the same user that reads the service's
     * standard input while it starts takes the authorization. The token separates the same
     * identities the operator names, and it separates no two processes.
     *
     * The file the authorizations live in is named only for the profile that keeps them in a
     * file: a profile that reads them from the standard input has no such file to name.
     *
     * @param profile the trust profile the service runs under, already decided.
     * @param authorizationPath the file of the authorizations, for the profile that reads a file.
     * @param authorizationCount how many authorizations the boundary holds.
     * @param sessions which sessions the composed service serves.
     */
    fun boundaryLines(
        profile: ServiceTrustProfile,
        authorizationPath: Path,
        authorizationCount: Int,
        sessions: ServeSessionModes,
    ): List<String> {
        val lines = mutableListOf(
            "trust-profile ${profile.word}",
            when (profile) {
                ServiceTrustProfile.TrustedLocal ->
                    "boundary file-system: any process of the same user may open this socket, and " +
                        "the authorization is in a file that any of them may read; the token " +
                        "separates the identities the operator names, not two processes of the " +
                        "same user"

                ServiceTrustProfile.PrivateAuth ->
                    "boundary not-on-disk: the authorization was read from the standard input and " +
                        "was written nowhere, and a process of the same user that reads the " +
                        "standard input while the service starts takes it; the token separates " +
                        "the identities the operator names, not two processes of the same user"
            },
        )
        if (profile == ServiceTrustProfile.TrustedLocal) {
            lines += "authorizations $authorizationCount in $authorizationPath; " +
                "a client presents the token of one of them"
        }
        lines += if (sessions.credentialSessionsServed) {
            "credential-sessions served: the local credential store was NOT opened; every " +
                "credential of every run comes from the controller that registered its session"
        } else {
            "credential-sessions closed: a run may not name a credential provider, and the " +
                "local credential store is the only source of a credential"
        }
        lines += if (sessions.toolSessionsServed) {
            "tool-sessions served: a run may name a tool provider, and the tools it asks for " +
                "come from the controller that registered its session"
        } else {
            "tool-sessions closed: a run may not name a tool provider, and the installations " +
                "of this machine are the only source of a tool"
        }
        return lines
    }

    /**
     * What this service may start, printed when it starts.
     *
     * ## Why this is printed at all
     *
     * Because a service that may start runs has to say WHICH runs it may start, and the
     * operator is the one who has to know it: the directories, the deadline, the budget and
     * the network are the whole promise, and a promise nobody reads is a promise nobody knows.
     *
     * ## Why a service without `--scripts` says so
     *
     * Because a service that could start nothing has to be told apart from a service that
     * could start everything: the first one answers questions and refuses starts, and the
     * operator has to know which of the two is running.
     *
     * @param policy the declaration the service was composed under, already read.
     */
    fun runsLines(policy: ServiceRunDeclaration): List<String> {
        val scriptsRoot = policy.scriptsRoot
        if (scriptsRoot == null) {
            return listOf("runs none: this service answers questions and starts no run")
        }
        return listOf(
            "scripts $scriptsRoot",
            "workspaces ${policy.workspacesRoot ?: "the product's own scratch"}",
            "run-deadline-ms ${policy.deadlineMillis}",
            "start-deadline-ms ${policy.startDeadlineMillis}",
            "max-supervised-runs ${policy.maxSupervisedRuns}",
            "run-network ${if (policy.allowNetwork) "allowed" else "denied"}",
        )
    }

    /**
     * The lane the substrate was opened in, printed when the service starts.
     *
     * ## Why this is printed at all
     *
     * Because a service that WRITES to the substrate is a different thing from one that only
     * reads it, and the operator is the one who has to know: the file is the operator's, and a
     * service that writes into it does so because somebody granted the right to cancel runs.
     *
     * The declaration is about the SERVICE, not about the file's permissions: a file that
     * cannot be written is refused at startup, and a service that says it writes is a service
     * that did open the write door.
     *
     * @param purpose the lane the store was opened in.
     */
    fun substrateLines(purpose: EventStorePurpose): List<String> = listOf(
        when (purpose) {
            EventStorePurpose.Write ->
                "substrate read-write: this service writes the terminal of a cancelled run"

            EventStorePurpose.Read ->
                "substrate read-only: this service reads the store it was given"

            EventStorePurpose.Produce ->
                "substrate read-write: this service writes the events of the runs it starts"
        },
    )

    /**
     * The steps of a failed closing, by step and kind.
     *
     * Only the step and the simple name of the cause's class travel into a line: no failure
     * message, and nothing read from the machine, crosses into the operator's stream.
     *
     * @param failures the failed steps of the closing, in the order they were attempted.
     */
    fun closeFailureLines(failures: List<ServeCompositionCloseFailure>): List<String> =
        failures.map { step -> "service close failed at ${step.step}: ${step.kind}" }
}
