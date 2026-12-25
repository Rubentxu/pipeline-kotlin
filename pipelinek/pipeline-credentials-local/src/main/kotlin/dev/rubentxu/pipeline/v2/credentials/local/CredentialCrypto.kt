package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStorePassphraseMismatchException
import org.bouncycastle.crypto.engines.AESWrapEngine
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter

/**
 * The key derivation and the key wrapping of the local secret store.
 *
 * Every operation here is a function of its arguments only: no file handles,
 * no locks and no cached state. The passphrase is passed in explicitly rather
 * than read from an instance field, which is what makes this object safe to
 * extract from [LocalSecretStore] without changing the derived key material.
 *
 * The framing of the store file is NOT here. What an entry looks like, with
 * what AAD it is sealed and what its bytes mean once they are open are
 * properties of the VERSION of the format, and [StoreCodec] is where the
 * version lives.
 */
internal object CredentialCrypto {

    /** The Argon2id memory cost, in KiB. The floor the store derives at. */
    const val OWASP_M = 19456

    /** The Argon2id iteration count. */
    const val OWASP_T = 2

    /** The Argon2id parallelism. */
    const val OWASP_P = 1

    /** The size of the data key, in bytes. */
    const val DEK_SIZE = 32

    /** The size of the wrapped data key, in bytes (RFC 3394 output for a 32-byte DEK). */
    const val WRAPPED_DEK_SIZE = DEK_SIZE + 8

    /**
     * The key that wraps the data key, derived from the passphrase under
     * [params].
     *
     * The parameters are used exactly as given: the caller hands in the
     * values the store header persisted, so a store published at the floor
     * derives at the floor and a store published above it derives above
     * it. Parameters below the floor or above the admissible maximum are
     * refused before any derivation runs.
     *
     * @param passphrase the passphrase of the store
     * @param params the parameters the header of the store persisted
     * @return the key-encryption key
     * @throws IllegalArgumentException when the parameters are below the
     *   floor or above the admissible maximum
     */
    fun deriveKek(passphrase: CharArray, params: KdfParams): ByteArray {
        require(!params.isBelowCurrentFloor()) {
            "the KDF parameters are below the minimum: " +
                "m=${params.m} KiB, t=${params.t}, p=${params.p} asks for less work than the floor allows"
        }
        require(!params.isAboveAdmissibleMaximum()) {
            "the KDF parameters exceed the admissible maximum: " +
                "m=${params.m} KiB, t=${params.t}, p=${params.p} asks for more work than a header may demand"
        }
        // Argon2id = Argon2Parameters.ARGON2_id = 2 (BouncyCastle convention)
        val argon = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withMemoryAsKB(params.m)
            .withIterations(params.t)
            .withParallelism(params.p)
            .withSalt(params.salt)
            .build()

        val generator = Argon2BytesGenerator()
        generator.init(argon)

        val kek = ByteArray(DEK_SIZE)
        generator.generateBytes(passphrase, kek)
        return kek
    }

    /**
     * Wraps the data key under the key-encryption key.
     *
     * @param kek the key-encryption key
     * @param dek the data key
     * @return the wrapped data key
     */
    fun wrapDek(kek: ByteArray, dek: ByteArray): ByteArray {
        // (RFC 3394) - wrap returns the ciphertext directly
        val kwp = AESWrapEngine()
        kwp.init(true, KeyParameter(kek))
        return kwp.wrap(dek, 0, dek.size)
    }

    /**
     * Unwraps the data key under the key-encryption key.
     *
     * @param kek the key-encryption key
     * @param wrapped the wrapped data key
     * @return the data key
     * @throws SecretStorePassphraseMismatchException when the key does not
     *   open the wrapped data key
     */
    fun unwrapDek(kek: ByteArray, wrapped: ByteArray): ByteArray {
        val kwp = AESWrapEngine()
        kwp.init(false, KeyParameter(kek))
        return try {
            kwp.unwrap(wrapped, 0, wrapped.size)
        } catch (e: org.bouncycastle.crypto.InvalidCipherTextException) {
            throw SecretStorePassphraseMismatchException()
        }
    }
}
