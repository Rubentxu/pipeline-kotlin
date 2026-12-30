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

    /**
     * Opens [fileBytes] under this session: the header they carry and
     * the wrapping key derived for this operation. The data key and
     * the entries are opened only when asked for, once each.
     */
    internal fun snapshot(fileBytes: ByteArray): Snapshot {
        val header = SecretEnvelope.decode(fileBytes).headerOrRefuse()
        return Snapshot(this, header, fileBytes, deriveKek(header))
    }

    /**
     * The store as ONE operation sees it: the file bytes, their header
     * and the wrapping key. The key and the entries are opened when
     * needed, because the paths that need them need them in a
     * different order. [close] wipes what the snapshot holds, whether
     * the operation ended well or badly.
     */
    internal class Snapshot(
        private val session: StoreSession,
        val header: StoreHeader,
        private val fileBytes: ByteArray,
        private val kek: SecretBuffer,
    ) : AutoCloseable {
        private var unwrappedDek: SecretBuffer? = null
        private var parsedEntries: Map<String, StoreEntry>? = null

        /** The key that opens the entries, unwrapped once per snapshot. */
        fun dek(): ByteArray {
            val already = unwrappedDek
            if (already != null) return already.bytes()
            session.keyUnwraps.incrementAndGet()
            val fresh = session.secret(CredentialCrypto.unwrapDek(kek.bytes(), header.wrappedDek))
            unwrappedDek = fresh
            return fresh.bytes()
        }

        /** The entries the file holds, parsed once per snapshot. */
        fun entries(): Map<String, StoreEntry> {
            val already = parsedEntries
            if (already != null) return already
            session.entryParses.incrementAndGet()
            val fresh = StoreCodec.of(header.version).read(fileBytes)
            parsedEntries = fresh
            return fresh
        }

        /** Wipes the keys this snapshot holds; closing twice is not an error. */
        override fun close() {
            unwrappedDek?.wipe()
            unwrappedDek = null
            kek.wipe()
        }
    }
}
