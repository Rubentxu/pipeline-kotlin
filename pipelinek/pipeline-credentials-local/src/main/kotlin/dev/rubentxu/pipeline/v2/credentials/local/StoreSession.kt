package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreClosedException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.StoreHeader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The session of a credential store: its passphrase, the fact that it
 * was accepted, and every secret buffer it still holds. The store
 * delegates the tramo from passphrase to open or refused here and
 * keeps the file, the locks and the publishing. A buffer handed out
 * through [secret] stays registered while it holds bytes, so [close]
 * still reaches it: closing releases the session's own material and
 * changes no cryptographic primitive.
 */
internal class StoreSession(private val passphrase: CharArray) {

    /** Whether the passphrase was accepted against a header it opened. */
    private var passphraseAccepted = false

    /** Whether this session has been closed; a closed session never reopens. */
    @Volatile
    private var closed = false

    /** The buffers holding key material now; a wipe deregisters its buffer. */
    private val liveSecrets = ConcurrentHashMap.newKeySet<SecretBuffer>()

    /** How many buffers still hold key material. It counts and nothing else. */
    internal val liveSecretBuffers: Int get() = liveSecrets.size

    /** How many times the wrapping key was derived from the passphrase. */
    internal val passphraseValidations = AtomicInteger()

    /** How many times a snapshot unwrapped the data key. */
    internal val keyUnwraps = AtomicInteger()

    /** How many times a snapshot parsed the entries of the file. */
    internal val entryParses = AtomicInteger()

    /**
     * Derives the wrapping key under the parameters [header] persisted,
     * as a buffer this session owns, and counts the derivation.
     */
    internal fun deriveKek(header: StoreHeader): SecretBuffer {
        passphraseValidations.incrementAndGet()
        val persisted = KdfParams(header.kdfM, header.kdfT, header.kdfP, header.kdfSalt)
        return secret(CredentialCrypto.deriveKek(passphrase, persisted))
    }

    /** Takes ownership of [bytes], registered until its own wipe deregisters it. */
    internal fun secret(bytes: ByteArray): SecretBuffer {
        val buffer = SecretBuffer.of(bytes) { liveSecrets.remove(it) }
        liveSecrets.add(buffer)
        return buffer
    }

    /**
     * Refuses when this session has been closed, naming the state and
     * no secret. @throws SecretStoreClosedException when closed.
     */
    internal fun requireOpen() {
        if (closed) {
            throw SecretStoreClosedException(
                "the credential store is closed: it holds no passphrase and it opens for nothing",
            )
        }
    }

    /**
     * Proves the passphrase against the header of [fileBytes], remembers
     * the fact and never the key: both keys die here, and once accepted
     * a second call derives nothing.
     */
    internal fun validatePassphrase(fileBytes: ByteArray) {
        if (passphraseAccepted) return
        val hdr = SecretEnvelope.decode(fileBytes).headerOrRefuse()
        val kek = deriveKek(hdr)
        try {
            secret(CredentialCrypto.unwrapDek(kek.bytes(), hdr.wrappedDek)).wipe()
        } finally {
            kek.wipe()
        }
        passphraseAccepted = true
    }

    /**
     * Ends the session, once: wipes the very passphrase array it was
     * given and every buffer it holds. Closing twice is not an error.
     */
    internal fun close() {
        if (closed) return
        closed = true
        passphrase.fill('\u0000')
        for (buffer in liveSecrets.toList()) {
            buffer.wipe()
        }
    }
}
