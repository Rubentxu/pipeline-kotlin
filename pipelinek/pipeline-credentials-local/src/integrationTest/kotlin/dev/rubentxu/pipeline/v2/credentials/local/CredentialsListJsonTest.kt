package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePassword
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The `list` inventory, as JSON and as text, over the real store.
 *
 * The `--json` form is for consumers: one object whose entries carry the
 * identifier, the kind, the scope and the state of each credential. Its
 * guarantee is the one the text form already keeps: a value that is IN the
 * store never reaches the report. Both forms are driven here over one
 * store holding one secret text and one username-password pair, each with
 * a value invented for the test, and both reports are read back whole:
 * the metadata has to be there, and neither value may be.
 *
 * The world outside the command is faked — a stream and an environment the
 * test owns. The command, the store and the file are real.
 */
class CredentialsListJsonTest {

    @TempDir
    lateinit var root: Path

    /** The passphrase the store is sealed with, owned by this test. */
    private val passphrase = "a passphrase this test owns"

    /** The value of the secret text, invented for this run and no other. */
    private val secretCanary = "canary-secret-" + UUID.randomUUID()

    /** The password of the pair, invented for this run and no other. */
    private val passwordCanary = "canary-password-" + UUID.randomUUID()

    /** The file the store lives in, named by the environment the command reads. */
    private fun storeFile(): Path = root.resolve("credentials.bin")

    /** The environment the command reads: where the store is, and the key that opens it. */
    private fun environment(): Map<String, String> = mapOf(
        CredentialsStorePath.ENV_VAR to storeFile().toString(),
        PASSPHRASE_ENV to passphrase,
    )

    /** What the command did: the fact the caller sees, and what it said on each stream. */
    private data class Answer(val outcome: CredentialsOutcome, val said: String, val refused: String)

    /** The command, with the world it reads. */
    private fun run(vararg args: String, stdin: String = ""): Answer {
        val said = ByteArrayOutputStream()
        val refused = ByteArrayOutputStream()
        val out = PrintStream(said, true, Charsets.UTF_8)
        val err = PrintStream(refused, true, Charsets.UTF_8)
        val outcome = MainCredentialsCli.main(
            args = arrayOf(*args),
            out = out,
            err = err,
            environment = environment(),
            stdin = ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)),
            passphraseReader = { null },
        )
        out.flush()
        err.flush()
        return Answer(
            outcome,
            said.toString(Charsets.UTF_8),
            refused.toString(Charsets.UTF_8),
        )
    }

    /** One secret text and one username-password pair, stored with their canary values. */
    private fun seedBoth() {
        val stored = run("add", "--from-stdin", "alpha-secret", stdin = "$secretCanary\n")
        assertEquals(CredentialsOutcome.ANSWERED, stored.outcome, "the secret text was not stored: ${stored.refused}")
        val seeding = LocalSecretStore(storeFile(), passphrase.toCharArray())
        try {
            seeding.add(
                CredentialsId("beta-login"),
                UsernamePassword(
                    CredentialsId("beta-login"),
                    CredentialScope.GLOBAL,
                    "operator",
                    passwordCanary.toByteArray(Charsets.UTF_8),
                ),
            )
        } finally {
            seeding.close()
        }
    }

    @Test
    fun `the json inventory carries ids kinds scopes and states, and no value`() {
        seedBoth()

        val listed = run("list", "--json")

        assertEquals(CredentialsOutcome.ANSWERED, listed.outcome, listed.refused)
        assertTrue(listed.refused.isEmpty(), "the refusal stream carries: ${listed.refused}")
        assertEquals(
            """{"credentials":[{"id":"alpha-secret","kind":"SecretText","scope":"GLOBAL","state":"present"},""" +
                """{"id":"beta-login","kind":"UsernamePassword","scope":"GLOBAL","state":"present"}]}""",
            listed.said.trim(),
            "the json inventory does not report the metadata the store holds",
        )
        assertFalse(listed.said.contains(secretCanary), "the json inventory publishes the secret text value")
        assertFalse(listed.said.contains(passwordCanary), "the json inventory publishes the password value")
    }

    @Test
    fun `the text inventory is unchanged, and carries no value either`() {
        seedBoth()

        val listed = run("list")

        assertEquals(CredentialsOutcome.ANSWERED, listed.outcome, listed.refused)
        assertTrue(listed.said.contains("Stored credentials:"), listed.said)
        assertTrue(listed.said.contains("alpha-secret"), listed.said)
        assertTrue(listed.said.contains("SecretText"), listed.said)
        assertTrue(listed.said.contains("beta-login"), listed.said)
        assertTrue(listed.said.contains("UsernamePassword"), listed.said)
        assertTrue(listed.said.contains("GLOBAL"), listed.said)
        assertFalse(listed.said.contains(secretCanary), "the text inventory publishes the secret text value")
        assertFalse(listed.said.contains(passwordCanary), "the text inventory publishes the password value")
    }

    @Test
    fun `the json inventory of an empty store is an empty array`() {
        val listed = run("list", "--json")

        assertEquals(CredentialsOutcome.ANSWERED, listed.outcome, listed.refused)
        assertEquals("""{"credentials":[]}""", listed.said.trim())
    }

    @Test
    fun `list refuses any token beside the one option it owns`() {
        val beside = run("list", "--json", "extra-arg-xyz")
        assertEquals(CredentialsOutcome.NOT_CARRIED_OUT, beside.outcome, beside.said)
        assertTrue(beside.said.isEmpty(), beside.said)
        assertTrue(beside.refused.contains("extra-arg-xyz"), beside.refused)

        val repeated = run("list", "--json", "--json")
        assertEquals(CredentialsOutcome.NOT_CARRIED_OUT, repeated.outcome, repeated.said)
        assertTrue(repeated.said.isEmpty(), repeated.said)
        assertTrue(repeated.refused.contains("--json"), repeated.refused)
    }

    private companion object {
        /** The environment variable the passphrase resolver reads. */
        const val PASSPHRASE_ENV = "PIPELINE_STORE_PASSPHRASE"
    }
}
