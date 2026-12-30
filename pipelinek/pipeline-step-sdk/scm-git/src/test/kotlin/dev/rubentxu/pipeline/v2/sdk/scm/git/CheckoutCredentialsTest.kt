package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.credentials.api.LinkedSecretReferenceNotFoundException
import dev.rubentxu.pipeline.v2.credentials.api.SecretStore
import dev.rubentxu.pipeline.v2.credentials.api.SecretStoreException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.MismatchedSecretException
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.LinkedSecretRef
import dev.rubentxu.pipeline.v2.domain.credentials.SecretFile
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.SshPrivateKey
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePassword
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The resolution of the credential a checkout declared.
 *
 * **The guarantee.** A declared name becomes a scoped capability only when
 * the store grants it: the kind the credential declares is the transport,
 * the bytes handed out are copies the store does not share, and every
 * refusal — no store, no entry, a kind a checkout cannot use, a passphrase
 * link that names the wrong shape — arrives before anything could act on a
 * credential that was never granted.
 *
 * **Why the instrument is the resolver itself.** The store is faked because
 * the question is what the resolver does with the store's answer; the real
 * store meeting the real checkout is certified by the integration lane.
 */
class CheckoutCredentialsTest {

    @Test
    fun `a checkout that declared no credential resolves to nothing and never asks the store`() {
        val store = HoldingStore(emptyMap())

        val resolved = CheckoutCredentials(store).resolve(credentialsId = null, requestStore = null)

        assertNull(resolved, "no declared credential means no granted capability, not a store question")
        assertEquals(0, store.getCalls, "the store was asked for a credential nobody declared")
    }

    @Test
    fun `a declared credential with no store is refused instead of silently dropped`() {
        val thrown = assertThrows<IllegalStateException> {
            CheckoutCredentials(configuredStore = null).resolve(DECLARED, requestStore = null)
        }

        assertTrue(
            thrown.message.orEmpty().contains(DECLARED.value) &&
                thrown.message.orEmpty().contains("MUST NOT be silently dropped"),
            "the refusal has to name the declared credential and say why falling back is refused: " +
                "${thrown.message}",
        )
    }

    @Test
    fun `a secret text resolves to a token that shares no bytes with the store`() {
        val raw = TOKEN.toByteArray()
        val store = HoldingStore(mapOf(DECLARED to SecretText(id = DECLARED, bytes = raw)))
        val resolved = CheckoutCredentials(store).resolve(DECLARED, requestStore = null)

        assertTrue(resolved is ScopedCredential.Token, "a secret text grants a token, got $resolved")
        val token = resolved as ScopedCredential.Token
        assertArrayEquals(raw, token.bytes, "the token carries something other than the stored secret")

        raw[0] = 'x'.code.toByte()
        assertArrayEquals(
            TOKEN.toByteArray(),
            token.bytes,
            "mutating the array the token was resolved from reached the token",
        )
        token.bytes[0] = 'y'.code.toByte()
        val stored = store.get(DECLARED) as SecretText
        assertEquals(
            'x'.code.toByte(),
            stored.bytes[0],
            "mutating the token reached the bytes the store holds ('x' is the mutation above; " +
                "a shared array would read 'y')",
        )
    }

    @Test
    fun `a user name and password resolve to Basic and the password is a copy`() {
        val password = PASSWORD.toByteArray()
        val store = HoldingStore(
            mapOf(DECLARED to UsernamePassword(id = DECLARED, username = USER, password = password)),
        )

        val resolved = CheckoutCredentials(store).resolve(DECLARED, requestStore = null)

        assertTrue(resolved is ScopedCredential.Basic, "a user name and password grant Basic, got $resolved")
        val basic = resolved as ScopedCredential.Basic
        assertEquals(USER, basic.username, "Basic carries a user name other than the stored one")
        assertArrayEquals(password, basic.password, "Basic carries a password other than the stored one")
        basic.password[0] = 'x'.code.toByte()
        assertArrayEquals(
            PASSWORD.toByteArray(),
            (store.get(DECLARED) as UsernamePassword).password,
            "mutating the granted password reached the store's own bytes",
        )
    }

    @Test
    fun `a private key without a passphrase resolves to Ssh carrying no passphrase`() {
        val key = SSH_KEY.toByteArray()
        val store = HoldingStore(
            mapOf(DECLARED to SshPrivateKey(id = DECLARED, username = "git", privateKey = key)),
        )

        val resolved = CheckoutCredentials(store).resolve(DECLARED, requestStore = null)

        assertTrue(resolved is ScopedCredential.Ssh, "a private key grants Ssh, got $resolved")
        val ssh = resolved as ScopedCredential.Ssh
        assertArrayEquals(key, ssh.privateKey, "Ssh carries a key other than the stored one")
        assertNull(ssh.passphrase, "a key that names no passphrase granted one anyway")
    }

    @Test
    fun `a private key resolves the passphrase its link names, as a copy`() {
        val passphrase = PASSPHRASE.toByteArray()
        val keyId = CredentialsId("ci-key")
        val passphraseId = CredentialsId("ci-passphrase")
        val store = HoldingStore(
            mapOf(
                keyId to SshPrivateKey(
                    id = keyId,
                    username = "git",
                    privateKey = SSH_KEY.toByteArray(),
                    passphraseRef = LinkedSecretRef(passphraseId),
                ),
                passphraseId to SecretText(id = passphraseId, bytes = passphrase),
            ),
        )

        val resolved = CheckoutCredentials(store).resolve(keyId, requestStore = null)

        assertTrue(resolved is ScopedCredential.Ssh, "a private key grants Ssh, got $resolved")
        val ssh = resolved as ScopedCredential.Ssh
        assertArrayEquals(passphrase, ssh.passphrase, "Ssh carries a passphrase other than the linked one")
        ssh.passphrase!![0] = 'x'.code.toByte()
        assertArrayEquals(
            PASSPHRASE.toByteArray(),
            (store.get(passphraseId) as SecretText).bytes,
            "mutating the granted passphrase reached the store's own bytes",
        )
    }

    @Test
    fun `a credential kind a checkout cannot use is refused by kind`() {
        val store = HoldingStore(
            mapOf(DECLARED to SecretFile(id = DECLARED, bytes = TOKEN.toByteArray())),
        )

        val thrown = assertThrows<MismatchedSecretException> {
            CheckoutCredentials(store).resolve(DECLARED, requestStore = null)
        }

        assertEquals(DECLARED, thrown.credentialId, "the refusal names a credential other than the declared one")
        assertEquals(
            "SecretText|UsernamePassword|SshPrivateKey",
            thrown.expectedKind,
            "the refusal does not say which kinds a checkout can use",
        )
        assertEquals("SecretFile", thrown.actualKind, "the refusal does not name the kind the store holds")
    }

    @Test
    fun `a store that does not hold the declared credential grants nothing`() {
        val store = HoldingStore(emptyMap())

        val thrown = assertThrows<IllegalArgumentException> {
            CheckoutCredentials(store).resolve(DECLARED, requestStore = null)
        }

        assertEquals(
            "Could not find credentials entry with ID '${DECLARED.value}'",
            thrown.message,
            "the refusal does not name the credential the store does not hold",
        )
        assertTrue(
            thrown.cause is SecretStoreException,
            "the store's refusal has to travel as the cause, got ${thrown.cause}",
        )
    }

    @Test
    fun `a passphrase link to a missing credential is refused by name`() {
        val missing = CredentialsId("ci-missing-passphrase")
        val keyId = CredentialsId("ci-key")
        val store = HoldingStore(
            mapOf(
                keyId to SshPrivateKey(
                    id = keyId,
                    username = "git",
                    privateKey = SSH_KEY.toByteArray(),
                    passphraseRef = LinkedSecretRef(missing),
                ),
            ),
        )

        val thrown = assertThrows<IllegalArgumentException> {
            CheckoutCredentials(store).resolve(keyId, requestStore = null)
        }

        assertEquals(
            "Could not find the passphrase credential '${missing.value}'",
            thrown.message,
            "the refusal does not name the passphrase credential the store does not hold",
        )
    }

    @Test
    fun `a passphrase link to anything but a single secret is refused by kind`() {
        val notSecret = CredentialsId("ci-not-a-secret")
        val keyId = CredentialsId("ci-key")
        val store = HoldingStore(
            mapOf(
                keyId to SshPrivateKey(
                    id = keyId,
                    username = "git",
                    privateKey = SSH_KEY.toByteArray(),
                    passphraseRef = LinkedSecretRef(notSecret),
                ),
                notSecret to UsernamePassword(
                    id = notSecret,
                    username = USER,
                    password = PASSWORD.toByteArray(),
                ),
            ),
        )

        val thrown = assertThrows<MismatchedSecretException> {
            CheckoutCredentials(store).resolve(keyId, requestStore = null)
        }

        assertEquals(notSecret, thrown.credentialId, "the refusal names a credential other than the linked one")
        assertEquals("SecretText", thrown.expectedKind, "the refusal does not say what a passphrase link may name")
        assertEquals(
            "UsernamePassword",
            thrown.actualKind,
            "the refusal does not name the kind the link actually names",
        )
    }

    @Test
    fun `the configured store wins over the request store and the request store is the fallback`() {
        val configured = HoldingStore(
            mapOf(DECLARED to SecretText(id = DECLARED, bytes = CONFIGURED_TOKEN.toByteArray())),
        )
        val requested = HoldingStore(
            mapOf(DECLARED to SecretText(id = DECLARED, bytes = REQUESTED_TOKEN.toByteArray())),
        )

        val preferred = CheckoutCredentials(configured).resolve(DECLARED, requestStore = requested)
        val fallback = CheckoutCredentials(configuredStore = null).resolve(DECLARED, requestStore = requested)

        assertArrayEquals(
            CONFIGURED_TOKEN.toByteArray(),
            (preferred as ScopedCredential.Token).bytes,
            "the store wired at composition did not win over the request's store",
        )
        assertArrayEquals(
            REQUESTED_TOKEN.toByteArray(),
            (fallback as ScopedCredential.Token).bytes,
            "with no configured store the request's store was not the one asked",
        )
    }

    /**
     * A store that holds the credentials it was given and refuses the rest
     * the way a real store refuses an absent entry.
     *
     * Only [get] is answered, because resolution only ever asks for that;
     * the rest of the interface is the storage surface, and a fake that
     * implemented it would be a second store.
     */
    private class HoldingStore(
        private val entries: Map<CredentialsId, Credential>,
    ) : SecretStore {

        var getCalls: Int = 0
            private set

        override fun get(id: CredentialsId): Credential {
            getCalls += 1
            return entries[id] ?: throw LinkedSecretReferenceNotFoundException(id)
        }

        override fun add(id: CredentialsId, credential: Credential) = unsupported()

        override fun put(id: CredentialsId, bytes: ByteArray) = unsupported()

        override fun getAsSecretHandle(id: CredentialsId): SecretHandle = unsupported()

        override fun getAsHandle(id: CredentialsId, partName: String): SecretHandle = unsupported()

        override fun list(): List<CredentialsId> = unsupported()

        override fun remove(id: CredentialsId) = unsupported()

        override fun rotate(id: CredentialsId, credential: Credential) = unsupported()

        override fun rotateBytes(id: CredentialsId, newBytes: ByteArray) = unsupported()

        override fun close() = Unit

        private fun unsupported(): Nothing =
            throw UnsupportedOperationException("this store only answers resolution")
    }

    private companion object {
        val DECLARED: CredentialsId = CredentialsId("ci-declared")

        /** A token that is not a token: it never leaves this machine. */
        const val TOKEN: String = "ci-token"

        /** A user name that is not a user name: it never leaves this machine. */
        const val USER: String = "ci-user"

        /** A password that is not a password: it never leaves this machine. */
        const val PASSWORD: String = "ci-password"

        /** A key that is not a key: the transport only carries its bytes. */
        const val SSH_KEY: String = "ci-private-key"

        /** A passphrase that is not a passphrase: it never leaves this machine. */
        const val PASSPHRASE: String = "ci-secret-42"

        /** The secret the configured store holds, told apart from the request's. */
        const val CONFIGURED_TOKEN: String = "ci-configured-token"

        /** The secret the request's store holds, told apart from the configured one. */
        const val REQUESTED_TOKEN: String = "ci-requested-token"
    }
}
