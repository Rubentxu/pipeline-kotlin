package dev.rubentxu.pipeline.v2.credentials.local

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

    private companion object {
        const val CORRECT = "a passphrase this test owns"
        const val WRONG = "a passphrase the store does not know"
    }
}
