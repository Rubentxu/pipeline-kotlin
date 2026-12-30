package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.StoreHeader
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreClosedException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStorePassphraseMismatchException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [StoreSession] is the tramo from passphrase to open or refused:
 * the right passphrase is accepted once, a wrong one is refused and
 * forgotten, a snapshot opens its keys once each, and the close
 * releases the session's own material. Every case is bytes made in
 * memory; nothing here touches a file.
 */
class StoreSessionTest {

    private val id = CredentialsId("session")
    private val salt = ByteArray(StoreCodec.SALT_SIZE) { 'S'.code.toByte() }
    private val dekBytes = ByteArray(CredentialCrypto.DEK_SIZE) { 7 }

    /** The store bytes sealed under [passphraseText], made in memory. */
    private fun storeBytes(passphraseText: String): ByteArray {
        val kek = CredentialCrypto.deriveKek(
            passphraseText.toCharArray(),
            KdfParams.OWASP_MIN.copy(salt = salt),
        )
        val header = StoreHeader(
            StoreCodec.magic(),
            StoreCodec.VERSION_CURRENT,
            KdfParams.OWASP_MIN.m,
            KdfParams.OWASP_MIN.t,
            KdfParams.OWASP_MIN.p,
            salt,
            CredentialCrypto.wrapDek(kek, dekBytes),
        )
        kek.fill(0)
        val entry = StoreTransition.seal(
            dekBytes, header, id, byteArrayOf(1, 2, 3), CredentialKinds.SECRET_TEXT,
        )
        return StoreTransition.encode(header, listOf(entry))
    }

    @Test
    fun `the right passphrase is accepted once and derives once`() {
        val session = StoreSession(CORRECT.toCharArray())
        val bytes = storeBytes(CORRECT)

        session.validatePassphrase(bytes)

        assertEquals(1, session.passphraseValidations.get(), "the proof derived once")
        assertEquals(0, session.liveSecretBuffers, "the proof kept a key it used")
        session.validatePassphrase(bytes)
        assertEquals(
            1,
            session.passphraseValidations.get(),
            "an accepted passphrase paid for a second derivation",
        )
    }

    @Test
    fun `a wrong passphrase is refused, holds no key and is not accepted`() {
        val session = StoreSession(WRONG.toCharArray())
        val bytes = storeBytes(CORRECT)

        val failure = assertThrows(SecretStorePassphraseMismatchException::class.java) {
            session.validatePassphrase(bytes)
        }

        assertFalse(
            failure.message?.contains(WRONG) == true,
            "the refusal named the passphrase it refused",
        )
        assertEquals(0, session.liveSecretBuffers, "the refusal kept the key it derived")
        assertThrows(SecretStorePassphraseMismatchException::class.java) {
            session.validatePassphrase(bytes)
        }
        assertEquals(
            2,
            session.passphraseValidations.get(),
            "a refused passphrase was remembered as accepted",
        )
        assertEquals(0, session.liveSecretBuffers, "the second refusal kept a key")
    }

    @Test
    fun `closing releases the passphrase and every buffer it holds`() {
        val passphrase = CORRECT.toCharArray()
        val session = StoreSession(passphrase)
        val buffer = session.secret(byteArrayOf(9, 9, 9))

        assertEquals(1, session.liveSecretBuffers, "the session did not hold its buffer")

        session.close()

        assertTrue(passphrase.all { it == '\u0000' }, "the passphrase survived the close")
        assertEquals(0, session.liveSecretBuffers, "the close kept a buffer it owned")
        assertThrows(IllegalStateException::class.java) { buffer.bytes() }
        session.close()
        assertTrue(passphrase.all { it == '\u0000' }, "the second close let the passphrase back")
        val failure = assertThrows(SecretStoreClosedException::class.java) {
            session.requireOpen()
        }
        assertTrue(
            failure.message?.contains("closed") == true,
            "the refusal did not name the state; it said: ${failure.message}",
        )
        assertFalse(
            failure.message?.contains(CORRECT) == true,
            "the refusal named the passphrase",
        )
    }

    @Test
    fun `a snapshot unwraps and parses once and its close wipes its keys`() {
        val session = StoreSession(CORRECT.toCharArray())
        val snapshot = session.snapshot(storeBytes(CORRECT))

        assertEquals(1, session.passphraseValidations.get(), "the snapshot derived more than once")
        assertEquals(1, session.liveSecretBuffers, "the snapshot held no wrapping key")
        assertArrayEquals(dekBytes, snapshot.dek())
        snapshot.dek()
        assertEquals(1, session.keyUnwraps.get(), "the snapshot unwrapped per call")
        assertTrue(snapshot.entries().containsKey(id.value), "the entry was not parsed")
        snapshot.entries()
        assertEquals(1, session.entryParses.get(), "the snapshot parsed per call")

        snapshot.close()

        assertEquals(0, session.liveSecretBuffers, "the closed snapshot kept a key")
        snapshot.close()
        assertThrows(IllegalStateException::class.java) { snapshot.dek() }
    }

    @Test
    fun `a snapshot under a wrong passphrase refuses at the unwrap and still wipes`() {
        val session = StoreSession(WRONG.toCharArray())
        val snapshot = session.snapshot(storeBytes(CORRECT))

        assertThrows(SecretStorePassphraseMismatchException::class.java) { snapshot.dek() }

        snapshot.close()
        assertEquals(0, session.liveSecretBuffers, "the refused snapshot kept its wrapping key")
    }

    private companion object {
        const val CORRECT = "a passphrase this test owns"
        const val WRONG = "a passphrase the store does not know"
    }
}
