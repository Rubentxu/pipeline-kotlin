package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.CredentialsStoreEmptySecretException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreClosedException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreTamperException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [RotationCommit] is the tramo from the store as it stands and the
 * rotation asked of it to the store committed or the failure
 * reported.
 *
 * Two kinds of evidence: a double of the owner's ports carries the
 * refusal cases — a closed session refuses every rotation without
 * proving the passphrase or deriving a key, and an empty rotation
 * is refused before anything is derived — and the real session over
 * a persistence that holds no file carries the absent-store cases,
 * where a rotation is refused and a removal writes nothing. Nothing
 * here publishes a store: the commit that leaves the previous
 * version readable and removes its temporary when the replacement
 * fails is exercised where a real file is read back.
 */
class RotationCommitTest {

    private val id = CredentialsId("rotation")

    /**
     * The lock file the absent-store rows leave next to their path:
     * taking the exclusive lock creates it, so each row removes it
     * and the tree the test ran in stays as it was.
     */
    @AfterEach
    fun removeAbsentLockSideEffect() {
        Files.deleteIfExists(Path.of("a path this test never writes.lock"))
    }

    /** A persistence over a path that holds no store file. */
    private fun absentPersistence(): StorePersistence = StorePersistence(
        Path.of("a path this test never writes"),
        AtomicStoreCommit,
        PosixCredentialStorePermissionGuard,
    ) {}

    /** A rotation over the real [session] and a store with no file. */
    private fun realRotation(session: StoreSession): RotationCommit = RotationCommit(
        persistence = absentPersistence(),
        requireOpen = { session.requireOpen() },
        validatePassphrase = { bytes -> session.validatePassphrase(bytes) },
        deriveKek = { header -> session.deriveKek(header) },
        secret = { bytes -> session.secret(bytes) },
        parsedEntries = { _, _ -> error("an absent store parsed entries") },
    )

    @Test
    fun `a closed port refuses every rotation without deriving a key`() {
        var validated = false
        var derived = false
        var buffered = false
        val rotation = RotationCommit(
            persistence = absentPersistence(),
            requireOpen = {
                throw SecretStoreClosedException("the credential store is closed")
            },
            validatePassphrase = {
                validated = true
                error("a closed rotation proved the passphrase")
            },
            deriveKek = {
                derived = true
                error("a closed rotation derived a key")
            },
            secret = {
                buffered = true
                error("a closed rotation buffered a key")
            },
            parsedEntries = { _, _ -> error("a closed rotation parsed entries") },
        )

        assertThrows(SecretStoreClosedException::class.java) { rotation.remove(id) }
        assertThrows(SecretStoreClosedException::class.java) {
            rotation.rotate(id, SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1)))
        }
        assertThrows(SecretStoreClosedException::class.java) {
            rotation.rotateBytes(id, byteArrayOf(1))
        }
        assertFalse(validated, "a refused removal proved the passphrase")
        assertFalse(derived, "a refused rotation derived a key")
        assertFalse(buffered, "a refused rotation buffered a key")
    }

    @Test
    fun `an empty rotation is refused before any key is derived`() {
        val session = StoreSession(CORRECT.toCharArray())
        val rotation = realRotation(session)

        assertThrows(CredentialsStoreEmptySecretException::class.java) {
            rotation.rotateBytes(id, byteArrayOf())
        }

        assertEquals(0, session.passphraseValidations.get(), "an empty rotation derived a key")
        assertEquals(0, session.liveSecretBuffers, "an empty rotation kept a key")
    }

    @Test
    fun `rotating a store that holds no file is refused and removing from it writes nothing`() {
        val session = StoreSession(CORRECT.toCharArray())
        val rotation = realRotation(session)

        val failure = assertThrows(SecretStoreTamperException::class.java) {
            rotation.rotate(id, SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1)))
        }
        assertTrue(
            failure.message?.contains("does not exist") == true,
            "the refusal did not say the store is not there; it said: ${failure.message}",
        )

        rotation.remove(id)

        assertEquals(0, session.passphraseValidations.get(), "an absent store derived a key")
        assertEquals(0, session.liveSecretBuffers, "an absent store kept a key")
    }

    @Test
    fun `closing the real session invalidates the rotation`() {
        val session = StoreSession(CORRECT.toCharArray())
        val rotation = realRotation(session)
        session.close()

        val failure = assertThrows(SecretStoreClosedException::class.java) {
            rotation.remove(id)
        }
        assertThrows(SecretStoreClosedException::class.java) {
            rotation.rotateBytes(id, byteArrayOf(1))
        }

        assertTrue(
            failure.message?.contains("closed") == true,
            "the refusal did not name the state; it said: ${failure.message}",
        )
        assertFalse(
            failure.message?.contains(CORRECT) == true,
            "the refusal named the passphrase",
        )
        assertEquals(
            0,
            session.passphraseValidations.get(),
            "a refused rotation derived a key from a closed session",
        )
    }

    private companion object {
        const val CORRECT = "a passphrase this test owns"
    }
}
