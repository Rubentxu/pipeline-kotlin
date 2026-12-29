package dev.rubentxu.pipeline.v2.application

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reading of the arguments of `serve`, tried without a process.
 *
 * ## The guarantee under trial
 *
 * The parser decides everything decidable from the arguments alone —the
 * required options, the trust profile, the paths the socket may not be, the
 * numbers of the declaration, the opt-in flags— and hands the verb a value
 * or a refusal. A request refused here starts nothing, because nothing was
 * opened yet: no authorizations read, no record of the starts read, no
 * socket bound.
 *
 * ## The capacity this serves
 *
 * An operator who mistyped a deadline learns it from the refusal, in the
 * words the taxonomy owns, without a half-started service behind it. And a
 * change to the vocabulary is tried here, cheaply, instead of by booting a
 * service over a substrate.
 *
 * ## Why this instrument
 *
 * The parser is a pure function of an array of arguments. Every row is
 * either a value whose fields are asserted one by one, or a refusal whose
 * exit code is read from the error itself. No socket, no store, no clock.
 */
class CliServeParserTest {

    @Test
    fun `a minimal request is read with the defaults the profile and the declaration carry`() {
        val invocation = parsed("--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/service.sock")

        assertEquals(ServiceTrustProfile.TrustedLocal, invocation.profile)
        assertEquals(Path.of("/tmp/authorizations"), invocation.authorizationPath)
        assertFalse(invocation.authorizationFileNamed)
        assertEquals(DEFAULT_RUN_DEADLINE_MILLIS, invocation.deadlineMillis)
        assertEquals(DEFAULT_START_DEADLINE_MILLIS, invocation.startDeadlineMillis)
        assertEquals(DEFAULT_MAX_SUPERVISED_RUNS, invocation.maxSupervisedRuns)
        assertFalse(invocation.allowNetwork)
        assertFalse(invocation.credentialSessions)
        assertFalse(invocation.toolSessions)
        assertNull(invocation.scriptsRoot)
        assertNull(invocation.workspacesRoot)
    }

    @Test
    fun `an explicit request is read as the operator wrote it`() {
        val invocation = parsed(
            "--db", "/tmp/store.db",
            "--control-root", "/tmp/control",
            "--socket", "/tmp/service.sock",
            "--authorization-file", "/tmp/named-authorizations",
            "--scripts", "scripts",
            "--workspaces", "/tmp/workspaces",
            "--run-deadline-ms", "5000",
            "--start-deadline-ms", "6000",
            "--max-supervised-runs", "7",
            "--run-allow-network",
            "--credential-sessions",
            "--tool-sessions",
        )

        assertEquals(Path.of("/tmp/named-authorizations"), invocation.authorizationPath)
        assertTrue(invocation.authorizationFileNamed)
        assertTrue(invocation.scriptsRoot!!.isAbsolute && invocation.scriptsRoot.endsWith("scripts"))
        assertEquals(Path.of("/tmp/workspaces"), invocation.workspacesRoot)
        assertEquals(5000L, invocation.deadlineMillis)
        assertEquals(6000L, invocation.startDeadlineMillis)
        assertEquals(7, invocation.maxSupervisedRuns)
        assertTrue(invocation.allowNetwork)
        assertTrue(invocation.credentialSessions)
        assertTrue(invocation.toolSessions)
    }

    @Test
    fun `each required option is named when it is missing`() {
        val missing = listOf(
            emptyArray<String>() to "--db <path>",
            arrayOf("--db", "/tmp/store.db") to "--control-root <path>",
            arrayOf("--db", "/tmp/store.db", "--control-root", "/tmp/control") to "--socket <path>",
        )

        for ((words, argument) in missing) {
            val error = rejected(*words)
            val named = assertInstanceOf(CliError.MissingRequiredArgument::class.java, error)
            assertEquals(argument, named.argument)
            assertEquals(2, error.toCliExit().code, "a missing option is an invalid argument")
        }
    }

    @Test
    fun `an option the verb does not own and a positional are refused as invalid arguments`() {
        val unknown = rejected("--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/s.sock", "--json")
        assertEquals(2, unknown.toCliExit().code)
        assertTrue(unknown.toString().contains("json"), "the refusal names the token: $unknown")

        val positional = rejected("extra")
        assertEquals(2, positional.toCliExit().code)
    }

    @Test
    fun `a trust profile this build does not serve is refused before anything is read`() {
        val error = rejected(
            "--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/s.sock",
            "--trust-profile", "open-to-the-world",
        )

        val unavailable = assertInstanceOf(CliError.ServiceUnavailable::class.java, error)
        assertEquals("trust-profile-unknown", unavailable.reason)
        assertEquals(4, error.toCliExit().code)
    }

    @Test
    fun `the socket may not be the store, the control root or the authorizations`() {
        val cases = listOf(
            arrayOf("--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/store.db"),
            arrayOf("--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/control"),
            arrayOf(
                "--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/s.sock",
                "--authorization-file", "/tmp/s.sock",
            ),
        )

        for (words in cases) {
            val error = rejected(*words)
            val unavailable = assertInstanceOf(CliError.ServiceUnavailable::class.java, error)
            assertEquals("socket-path-is-reserved", unavailable.reason, "refused: ${words.joinToString(" ")}")
            assertEquals(4, error.toCliExit().code)
        }
    }

    @Test
    fun `the private-auth profile and a named file are refused together`() {
        val error = rejected(
            "--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/s.sock",
            "--trust-profile", "private-auth",
            "--authorization-file", "/tmp/authorizations",
        )

        val unavailable = assertInstanceOf(CliError.ServiceUnavailable::class.java, error)
        assertEquals("authorization-file-refused-by-the-profile", unavailable.reason)
        assertEquals(4, error.toCliExit().code)
    }

    @Test
    fun `a number of the declaration that is not positive is refused by name`() {
        val prefix = arrayOf("--db", "/tmp/store.db", "--control-root", "/tmp/control", "--socket", "/tmp/s.sock")
        val cases = listOf(
            arrayOf("--run-deadline-ms", "0"),
            arrayOf("--run-deadline-ms", "abc"),
            arrayOf("--start-deadline-ms", "-1"),
            arrayOf("--max-supervised-runs", "0"),
            arrayOf("--max-supervised-runs", "two"),
        )

        for (suffix in cases) {
            val error = rejected(*(prefix + suffix))
            val unavailable = assertInstanceOf(CliError.ServiceUnavailable::class.java, error)
            assertEquals("run-policy-refused", unavailable.reason, "refused: ${suffix.joinToString(" ")}")
            assertEquals(4, error.toCliExit().code)
        }
    }

    private fun parsed(vararg words: String): ServeInvocation {
        val result = CliServeParser.parse(words.copyOf())
        return assertInstanceOf(ServeParseResult.Parsed::class.java, result, "refused: $result").invocation
    }

    private fun rejected(vararg words: String): CliError {
        val result = CliServeParser.parse(words.copyOf())
        return assertInstanceOf(ServeParseResult.Rejected::class.java, result, "parsed: $result").error
    }
}
