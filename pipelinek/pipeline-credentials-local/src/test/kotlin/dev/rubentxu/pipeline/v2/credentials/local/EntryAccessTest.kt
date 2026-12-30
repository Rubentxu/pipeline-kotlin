package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.api.CredentialsStoreProjectionException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreClosedException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreTamperException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.StoreHeader
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePassword
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [EntryAccess] is the tramo from an entry identifier and the opened
 * session to the credential, handle or metadata it names.
 *
 * Two kinds of evidence: a double of the owner's port carries the
 * error case — a closed session refuses every operation without ever
 * opening a snapshot — and the real session over bytes made in memory
 * carries the access itself, including the metadata listing that
 * opens no entry. Nothing here touches a file: the persistence the
 * double is handed is never called, because a closed access refuses
 * before it writes.
 */
class EntryAccessTest {

    private val id = CredentialsId("entry")
    private val salt = ByteArray(StoreCodec.SALT_SIZE) { 'S'.code.toByte() }
    private val dekBytes = ByteArray(CredentialCrypto.DEK_SIZE) { 7 }

    /** A persistence that only exists so the access can be built. */
    private fun unusedPersistence(): StorePersistence = StorePersistence(
        Path.of("a path this test never touches"),
        AtomicStoreCommit,
        PosixCredentialStorePermissionGuard,
    ) {}

    /** The header sealed under [passphraseText] in these fixtures. */
    private fun header(passphraseText: String): StoreHeader {
        val kek = CredentialCrypto.deriveKek(
            passphraseText.toCharArray(),
            KdfParams.OWASP_MIN.copy(salt = salt),
        )
        val built = StoreHeader(
            StoreCodec.magic(),
            StoreCodec.VERSION_CURRENT,
            KdfParams.OWASP_MIN.m,
            KdfParams.OWASP_MIN.t,
            KdfParams.OWASP_MIN.p,
            salt,
            CredentialCrypto.wrapDek(kek, dekBytes),
        )
        kek.fill(0)
        return built
    }

    /** Store bytes holding the serialized [credential] under [id]. */
    private fun storeBytes(
        passphraseText: String,
        credential: dev.rubentxu.pipeline.v2.domain.credentials.Credential,
    ): ByteArray {
        val hdr = header(passphraseText)
        val entry = StoreTransition.seal(
            dekBytes,
            hdr,
            id,
            CredentialSerializer.serializeCredential(credential),
            CredentialKinds.idOf(credential),
        )
        return StoreTransition.encode(hdr, listOf(entry))
    }

    /** An access over the real [session], reading [bytes] as its snapshot. */
    private fun realAccess(session: StoreSession, bytes: ByteArray): EntryAccess = EntryAccess(
        persistence = unusedPersistence(),
        requireOpen = { session.requireOpen() },
        snapshot = { session.snapshot(bytes) },
        validatedBytes = { bytes.also { session.validatePassphrase(it) } },
        deriveKek = { hdr -> session.deriveKek(hdr) },
        secret = { raw -> session.secret(raw) },
        parsedEntries = { source, fileBytes ->
            if (fileBytes == null || fileBytes.size <= StoreCodec.HEADER_SIZE) {
                emptyMap()
            } else {
                StoreCodec.of(source.version).read(fileBytes)
            }
        },
    )

    @Test
    fun `a closed port refuses every access without opening a snapshot`() {
        var snapshotOpened = false
        var bytesRead = false
        val access = EntryAccess(
            persistence = unusedPersistence(),
            requireOpen = {
                throw SecretStoreClosedException("the credential store is closed")
            },
            snapshot = {
                snapshotOpened = true
                error("a closed access opened a snapshot")
            },
            validatedBytes = {
                bytesRead = true
                null
            },
            deriveKek = { error("a closed access derived a key") },
            secret = { error("a closed access buffered a key") },
            parsedEntries = { _, _ -> error("a closed access parsed entries") },
        )

        assertThrows(SecretStoreClosedException::class.java) { access.get(id) }
        assertThrows(SecretStoreClosedException::class.java) { access.getAsSecretHandle(id) }
        assertThrows(SecretStoreClosedException::class.java) { access.getAsHandle(id, "value") }
        assertThrows(SecretStoreClosedException::class.java) { access.list() }
        assertThrows(SecretStoreClosedException::class.java) { access.listMetadata() }
        assertThrows(SecretStoreClosedException::class.java) { access.put(id, byteArrayOf(1)) }
        assertThrows(SecretStoreClosedException::class.java) {
            access.add(id, SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1)))
        }
        assertFalse(snapshotOpened, "a refused access opened a snapshot")
        assertFalse(bytesRead, "a refused listing read the store bytes")
    }

    @Test
    fun `the real access answers the credential, the handle and the part`() {
        val secret = "a secret this test owns".toByteArray()
        val credential = SecretText(id, CredentialScope.GLOBAL, secret)
        val session = StoreSession(CORRECT.toCharArray())
        val access = realAccess(session, storeBytes(CORRECT, credential))

        val resolved = access.get(id)
        assertTrue(resolved is SecretText, "the resolved credential was not secret text")
        assertArrayEquals(secret, (resolved as SecretText).bytes)
        assertArrayEquals(secret, access.getAsSecretHandle(id).bytesView())
        assertArrayEquals(secret, access.getAsHandle(id, "value").bytesView())
        assertEquals(0, session.liveSecretBuffers, "the access kept a key after answering")
    }

    @Test
    fun `a missing entry is answered before the key is unwrapped`() {
        val session = StoreSession(CORRECT.toCharArray())
        val credential = SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1, 2, 3))
        val access = realAccess(session, storeBytes(CORRECT, credential))

        val failure = assertThrows(SecretStoreTamperException::class.java) {
            access.getAsSecretHandle(CredentialsId("absent"))
        }

        assertTrue(
            failure.message?.contains("not found") == true,
            "the refusal did not say the credential is not there; it said: ${failure.message}",
        )
        assertEquals(0, session.keyUnwraps.get(), "the lookup unwrapped the key first")
    }

    @Test
    fun `a credential that is not one secret is refused naming its kind`() {
        val session = StoreSession(CORRECT.toCharArray())
        val credential = UsernamePassword(
            id,
            CredentialScope.GLOBAL,
            "an owner",
            "a password this test owns".toByteArray(),
        )
        val access = realAccess(session, storeBytes(CORRECT, credential))

        val failure = assertThrows(CredentialsStoreProjectionException::class.java) {
            access.getAsSecretHandle(id)
        }

        assertEquals("UsernamePassword", failure.foundKind)
        assertFalse(
            failure.message.orEmpty().contains("a password this test owns"),
            "the refusal carried the password it refused to hand over",
        )
    }

    @Test
    fun `an entry sealed for another identifier does not open`() {
        val session = StoreSession(CORRECT.toCharArray())
        val credential = SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1, 2, 3))
        val bytes = storeBytes(CORRECT, credential)
        val access = realAccess(session, bytes)
        val hdr = SecretEnvelope.decode(bytes).headerOrRefuse()
        val entry = StoreCodec.of(hdr.version).read(bytes).getValue(id.value)
        val other = CredentialsId("another entry")

        val failure = assertThrows(SecretStoreTamperException::class.java) {
            access.openEntry(entry, hdr, other, StoreCodec.of(hdr.version), dekBytes)
        }

        assertTrue(
            failure.message?.contains(other.value) == true,
            "the tamper refusal did not name the entry; it said: ${failure.message}",
        )
    }

    @Test
    fun `the listing answers metadata only and unwraps no key`() {
        val session = StoreSession(CORRECT.toCharArray())
        val credential = SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1, 2, 3))
        val access = realAccess(session, storeBytes(CORRECT, credential))

        assertEquals(listOf(id), access.list())
        val metadata = access.listMetadata()

        assertEquals(
            listOf(CredentialMetadata(id.value, "SecretText", "GLOBAL", "present")),
            metadata,
            "the listing answered more than metadata",
        )
        assertEquals(0, session.keyUnwraps.get(), "the listing opened an entry to describe it")
    }

    @Test
    fun `closing the real session invalidates the access`() {
        val session = StoreSession(CORRECT.toCharArray())
        val credential = SecretText(id, CredentialScope.GLOBAL, byteArrayOf(1, 2, 3))
        val access = realAccess(session, storeBytes(CORRECT, credential))
        access.getAsSecretHandle(id)
        val derivations = session.passphraseValidations.get()

        session.close()

        assertThrows(SecretStoreClosedException::class.java) { access.get(id) }
        assertThrows(SecretStoreClosedException::class.java) { access.listMetadata() }
        assertEquals(
            derivations,
            session.passphraseValidations.get(),
            "a refused access derived a key from a closed session",
        )
    }

    private companion object {
        const val CORRECT = "a passphrase this test owns"
    }
}
