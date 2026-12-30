package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The messages of `serve`, from facts already read.
 *
 * ## The guarantee under trial
 *
 * The refusal, the boundary, the declaration of the runs, the lane of the substrate and a
 * failed closing are said in the same words, with the same counts and the same exit the
 * taxonomy declares, as they were said before the messages had an owner of their own. The
 * file a profile does not keep is named by no line, no failure message travels into a
 * closing line, and the two session opt-ins compose into the valid modes only: asking for
 * the credential sessions serves the tool sessions with them.
 *
 * ## The capacity this serves
 *
 * The operator reads one set of words for what the service serves and for why it did not
 * start, and a consumer of the boundary reads the same words through the entry it already
 * calls.
 *
 * ## Why this instrument
 *
 * The cheapest instrument that can fail is a table of cases over the messages themselves:
 * already-read facts in, lines out. No socket, no store and no process is started, and the
 * declaration rides on a registry read from a store that holds nothing. The expected lines
 * are the words in force before the extraction, so a changed word, a changed count or a
 * named file that must stay unnamed turns a row red.
 */
class ServeMessagesTest {

    @Test
    fun `the session modes are the valid cases the two opt-ins compose`() {
        assertEquals(ServeSessionModes.LocalStore, ServeSessionModes.of(false, false))
        assertEquals(ServeSessionModes.ToolSessions, ServeSessionModes.of(false, true))
        assertEquals(
            ServeSessionModes.CredentialSessions,
            ServeSessionModes.of(true, true),
            "the sealed service serves the tool sessions with the credential ones",
        )
        assertEquals(
            ServeSessionModes.CredentialSessions,
            ServeSessionModes.of(true, false),
            "credential sessions without the tool opt-in still compose the sealed mode",
        )
    }

    @Test
    fun `the boundary of the file profile names its file and its count and closes both sessions`() {
        val lines = ServeMessages.boundaryLines(
            profile = ServiceTrustProfile.TrustedLocal,
            authorizationPath = AUTHORIZATIONS,
            authorizationCount = 3,
            sessions = ServeSessionModes.LocalStore,
        )

        assertEquals(
            listOf(
                "trust-profile trusted-local",
                FILE_BOUNDARY,
                "authorizations 3 in $AUTHORIZATIONS; a client presents the token of one of them",
                CREDENTIALS_CLOSED,
                TOOLS_CLOSED,
            ),
            lines,
        )
    }

    @Test
    fun `the boundary of the standard input profile names no file`() {
        val lines = ServeMessages.boundaryLines(
            profile = ServiceTrustProfile.PrivateAuth,
            authorizationPath = AUTHORIZATIONS,
            authorizationCount = 3,
            sessions = ServeSessionModes.LocalStore,
        )

        assertEquals(
            listOf(
                "trust-profile private-auth",
                STANDARD_INPUT_BOUNDARY,
                CREDENTIALS_CLOSED,
                TOOLS_CLOSED,
            ),
            lines,
        )
        assertFalse(
            lines.any { line -> line.contains(AUTHORIZATIONS.toString()) },
            "a profile that keeps the authorization off the disk has no file to name",
        )
    }

    @Test
    fun `the boundary of a sealed service serves both sessions`() {
        val lines = ServeMessages.boundaryLines(
            profile = ServiceTrustProfile.TrustedLocal,
            authorizationPath = AUTHORIZATIONS,
            authorizationCount = 1,
            sessions = ServeSessionModes.CredentialSessions,
        )

        assertEquals(CREDENTIALS_SERVED, lines[3])
        assertEquals(TOOLS_SERVED, lines[4])
        assertEquals(5, lines.size, "the count line stands between the boundary and the sessions")
    }

    @Test
    fun `the boundary of a tool-only service serves only the tools`() {
        val lines = ServeMessages.boundaryLines(
            profile = ServiceTrustProfile.PrivateAuth,
            authorizationPath = AUTHORIZATIONS,
            authorizationCount = 1,
            sessions = ServeSessionModes.ToolSessions,
        )

        assertEquals(CREDENTIALS_CLOSED, lines[2])
        assertEquals(TOOLS_SERVED, lines[3])
        assertEquals(4, lines.size, "no count line is printed for the standard input profile")
    }

    @Test
    fun `a service that starts no run says so in one line`() {
        val lines = ServeMessages.runsLines(
            policy(scriptsRoot = null, workspacesRoot = null, allowNetwork = false),
        )

        assertEquals(
            listOf("runs none: this service answers questions and starts no run"),
            lines,
            "a service that could start nothing is told apart from one that could start everything",
        )
    }

    @Test
    fun `a service that may start runs names its directories and its budget`() {
        val lines = ServeMessages.runsLines(
            policy(
                scriptsRoot = Path.of("/srv/scripts"),
                workspacesRoot = Path.of("/srv/workspaces"),
                allowNetwork = true,
            ),
        )

        assertEquals(
            listOf(
                "scripts /srv/scripts",
                "workspaces /srv/workspaces",
                "run-deadline-ms 1234",
                "start-deadline-ms 2345",
                "max-supervised-runs 7",
                "run-network allowed",
            ),
            lines,
        )
    }

    @Test
    fun `a service without workspaces names the scratch and a closed network`() {
        val lines = ServeMessages.runsLines(
            policy(
                scriptsRoot = Path.of("/srv/scripts"),
                workspacesRoot = null,
                allowNetwork = false,
            ),
        )

        assertEquals("workspaces the product's own scratch", lines[1])
        assertEquals("run-network denied", lines[5])
        assertEquals(6, lines.size)
    }

    @Test
    fun `each lane of the substrate is said as it was opened`() {
        assertEquals(
            listOf("substrate read-only: this service reads the store it was given"),
            ServeMessages.substrateLines(EventStorePurpose.Read),
        )
        assertEquals(
            listOf("substrate read-write: this service writes the terminal of a cancelled run"),
            ServeMessages.substrateLines(EventStorePurpose.Write),
        )
        assertEquals(
            listOf("substrate read-write: this service writes the events of the runs it starts"),
            ServeMessages.substrateLines(EventStorePurpose.Produce),
        )
    }

    @Test
    fun `a refusal says the error under this verb, then the usage, with the declared exit`() {
        val error = CliError.ServiceUnavailable("some-reason", "some detail")

        assertEquals(
            listOf("serve: the service cannot start: some-reason", "some detail", SERVE_USAGE),
            ServeMessages.refusalLines(error),
        )
        val exit = assertInstanceOf(CliExit.RuntimeNotAvailable::class.java, error.toCliExit())
        assertEquals(4, exit.code, "the category the taxonomy declares for the error is unchanged")
    }

    @Test
    fun `a failed closing is told by step and kind and by nothing the machine said`() {
        val lines = ServeMessages.closeFailureLines(
            listOf(
                ServeCompositionCloseFailure(
                    "store",
                    IllegalStateException("the store at /srv/secret.db cannot be reached"),
                ),
                ServeCompositionCloseFailure("server", IllegalArgumentException("a secret detail")),
            ),
        )

        assertEquals(
            listOf(
                "service close failed at store: IllegalStateException",
                "service close failed at server: IllegalArgumentException",
            ),
            lines,
        )
        assertFalse(lines.any { line -> line.contains("secret") }, "no failure message travels")
        assertFalse(lines.any { line -> line.contains("/srv") }, "no path of the machine travels")
    }

    @Test
    fun `the entry consumers already call prints the lines of the messages`() {
        val bytes = ByteArrayOutputStream()
        val out = PrintStream(bytes, true, Charsets.UTF_8.name())
        describeBoundary(
            out = out,
            profile = ServiceTrustProfile.TrustedLocal,
            authorizationPath = AUTHORIZATIONS,
            authorizationCount = 2,
            credentialSessions = true,
            toolSessions = false,
        )
        out.flush()

        val printed = bytes.toString(Charsets.UTF_8).lines().filter { line -> line.isNotEmpty() }
        assertEquals(
            ServeMessages.boundaryLines(
                ServiceTrustProfile.TrustedLocal,
                AUTHORIZATIONS,
                2,
                ServeSessionModes.CredentialSessions,
            ),
            printed,
            "the consumer entry and the messages say the same words in the same order",
        )
        assertTrue(printed.contains(TOOLS_SERVED), "the sealed service serves the tools too: $printed")
    }

    /** A declaration over an empty record, with the deadlines and budget every row shares. */
    private fun policy(
        scriptsRoot: Path?,
        workspacesRoot: Path?,
        allowNetwork: Boolean,
    ): ServiceRunDeclaration {
        val reading = assertInstanceOf(
            ServiceStartRegistryReading.Read::class.java,
            ServiceStartRegistry.read(EmptyStore()),
        )
        return ServiceRunDeclaration(
            scriptsRoot = scriptsRoot,
            workspacesRoot = workspacesRoot,
            deadlineMillis = 1234L,
            startDeadlineMillis = 2345L,
            maxSupervisedRuns = 7,
            allowNetwork = allowNetwork,
            registry = reading.registry,
        )
    }

    /** A record of starts that holds nothing, in the memory of the test. */
    private class EmptyStore : ServiceStartStore {

        override val location: String = "the memory of the test"

        override fun read(): String? = null

        override fun write(document: String): Unit = error("reading a declaration writes nothing")
    }

    private companion object {
        val AUTHORIZATIONS: Path = Path.of("/srv/authorizations")

        const val FILE_BOUNDARY: String =
            "boundary file-system: any process of the same user may open this socket, and " +
                "the authorization is in a file that any of them may read; the token " +
                "separates the identities the operator names, not two processes of the same user"

        const val STANDARD_INPUT_BOUNDARY: String =
            "boundary not-on-disk: the authorization was read from the standard input and " +
                "was written nowhere, and a process of the same user that reads the " +
                "standard input while the service starts takes it; the token separates " +
                "the identities the operator names, not two processes of the same user"

        const val CREDENTIALS_SERVED: String =
            "credential-sessions served: the local credential store was NOT opened; every " +
                "credential of every run comes from the controller that registered its session"

        const val CREDENTIALS_CLOSED: String =
            "credential-sessions closed: a run may not name a credential provider, and the " +
                "local credential store is the only source of a credential"

        const val TOOLS_SERVED: String =
            "tool-sessions served: a run may name a tool provider, and the tools it asks for " +
                "come from the controller that registered its session"

        const val TOOLS_CLOSED: String =
            "tool-sessions closed: a run may not name a tool provider, and the installations " +
                "of this machine are the only source of a tool"
    }
}
