package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * The parameters the header persists are the parameters the derivation runs.
 *
 * ## The guarantee
 * What is written is what is used. A store file whose header carries
 * stronger-than-floor parameters opens, and opens read back the credential
 * it holds, only if the key that unwraps its data key was derived under
 * those persisted parameters: deriving at any other parameters produces a
 * different key, the wrapped data key does not open, and the store refuses
 * the passphrase. The same file read back through the codec hands those
 * parameters back unchanged.
 *
 * A header rewritten to ask for less work than the floor allows, or for
 * more work than the admissible maximum, is refused as tampered before
 * any derivation runs. Weakening a store by editing its header is not a
 * way in, and inflating a header is not a way to make whoever opens the
 * store pay for an unbounded derivation.
 *
 * Stores written with the floor values -- the values every store this
 * product has published carries in its header -- keep opening: the floor
 * parameters are admissible parameters like any others in range, and a
 * fresh store publishes exactly them.
 *
 * ## Why this test is an INTEGRATION test
 * The unit tests pin the pieces separately: the codec hands persisted
 * parameters back and refuses the ones out of range, and the derivation
 * consumes the parameters it is handed. What no unit test can see is
 * whether the store actually connects the two -- whether the values its
 * header read are the values its derivation runs. That connection is
 * observable only over a real file: the store has to unwrap a data key
 * that was wrapped under the persisted parameters, or say so.
 *
 * ## What is faked
 * The world outside the process and nothing else. The store file is a
 * real file in a directory the test owns, the passphrase is a constant
 * this test supplies through the resolver's environment map, and the
 * stronger store file below is written by the codec itself, the one
 * authority over the shape of the file. No clock, no subprocess and no
 * network.
 */
class CredentialsStoreKdfParamsTest {

    /** The home directory the store's path authority resolves against. */
    @TempDir
    lateinit var home: Path

    private val passphrase = "a passphrase this test owns"
    private val credential = CredentialsId("kdf-bound")

    /** The secret the store files below hold. */
    private val secret = "a secret under persisted parameters".toByteArray()

    /** The salt of the stronger store file this test writes. */
    private val salt: ByteArray = ByteArray(LocalSecretStore.SALT_SIZE).also { SecureRandom().nextBytes(it) }

    /** The data key of the stronger store file this test writes. */
    private val dek: ByteArray = ByteArray(LocalSecretStore.DEK_SIZE).also { SecureRandom().nextBytes(it) }

    /** The store file, as the one authority for the store's location names it. */
    private fun storeFile(): Path =
        CredentialsStorePath.resolve(envValue = null, userHome = home)

    /** A store over [storeFile], opened with the passphrase this test owns. */
    private fun openStore(): LocalSecretStore =
        LocalSecretStore(
            file = storeFile(),
            passphrase = PassphraseResolver.resolve(
                env = mapOf(PASSPHRASE_ENV to passphrase),
                ttyReader = { null },
            ),
        )

    @Test
    fun `a store whose header persists stronger parameters opens under those parameters`() {
        writeStrongerStore()

        val read = assertInstanceOf(SecretText::class.java, openStore().get(credential))

        assertArrayEquals(
            secret,
            read.bytes,
            "the credential did not open under the parameters its header persists",
        )
        val persisted = StoreCodec.readHeader(Files.readAllBytes(storeFile()))
        assertEquals(32_768, persisted.kdfM, "the persisted memory is the stronger memory")
        assertEquals(3, persisted.kdfT, "the persisted iterations are the stronger iterations")
        assertEquals(2, persisted.kdfP, "the persisted parallelism is the stronger parallelism")
    }

    @Test
    fun `a store written at the floor values still opens`() {
        val store = openStore()
        store.put(credential, secret)

        val persisted = StoreCodec.readHeader(Files.readAllBytes(storeFile()))
        assertEquals(19_456, persisted.kdfM, "a new store publishes the floor memory")
        assertEquals(2, persisted.kdfT, "a new store publishes the floor iterations")
        assertEquals(1, persisted.kdfP, "a new store publishes the floor parallelism")

        val read = assertInstanceOf(SecretText::class.java, openStore().get(credential))
        assertArrayEquals(secret, read.bytes, "a floor store did not reopen with its secret")
    }

    @Test
    fun `a header rewritten below the floor is refused before any derivation`() {
        openStore().put(credential, secret)
        rewriteHeaderInt(offset = M_OFFSET, value = 8_192)
        rewriteHeaderInt(offset = T_OFFSET, value = 1)

        val failure = assertThrows<LocalSecretStore.SecretStoreTamperException> { openStore().list() }

        assertTrue(
            failure.message?.contains("below the minimum") == true,
            "the refusal must say the parameters are below the minimum; it said: ${failure.message}",
        )
    }

    @Test
    fun `a header rewritten above the admissible maximum is refused before any derivation`() {
        openStore().put(credential, secret)
        rewriteHeaderInt(offset = M_OFFSET, value = KdfParams.MAX_M + 1)

        val failure = assertThrows<LocalSecretStore.SecretStoreTamperException> { openStore().list() }

        assertTrue(
            failure.message?.contains("exceed the admissible maximum") == true,
            "the refusal must say the parameters exceed the maximum; it said: ${failure.message}",
        )
    }

    /**
     * Writes a current-format store whose header persists parameters
     * stronger than the floor, holding [secret] under [credential].
     *
     * The wrapping key is derived straight from the Argon2 generator with
     * those stronger parameters, NOT through the derivation under test:
     * a setup that derives through the code it exercises would move with
     * that code, and the test would pass however the store derived. The
     * data key is wrapped under that key, and the entry is sealed under
     * the header that carries the stronger parameters, so the file opens
     * only for a derivation that runs them.
     */
    private fun writeStrongerStore() {
        val stronger = KdfParams(m = 32_768, t = 3, p = 2, salt = salt)
        val kek = deriveIndependently(stronger)
        val header = LocalSecretStore.StoreHeader(
            StoreCodec.magic(),
            StoreCodec.VERSION_CURRENT,
            stronger.m,
            stronger.t,
            stronger.p,
            salt,
            CredentialCrypto.wrapDek(kek, dek),
        )
        val format = StoreCodec.of(StoreCodec.VERSION_CURRENT)
        val credentialBytes = CredentialSerializer.serializeCredential(
            SecretText(credential, CredentialScope.GLOBAL, secret),
        )
        val sealed = AeadCipher.encrypt(dek, credentialBytes, format.aad(header, credential, CredentialKinds.SECRET_TEXT))

        val file = storeFile()
        file.parent?.let { Files.createDirectories(it) }
        val out = ByteArrayOutputStream()
        StoreCodec.writeHeader(out, header)
        out.write(format.encode(StoreEntry(credential, sealed, CredentialKinds.SECRET_TEXT)))
        Files.write(file, out.toByteArray())
    }

    /** Derives the wrapping key for [params] straight from the Argon2 generator. */
    private fun deriveIndependently(params: KdfParams): ByteArray {
        val generator = org.bouncycastle.crypto.generators.Argon2BytesGenerator()
        generator.init(
            org.bouncycastle.crypto.params.Argon2Parameters.Builder(org.bouncycastle.crypto.params.Argon2Parameters.ARGON2_id)
                .withMemoryAsKB(params.m)
                .withIterations(params.t)
                .withParallelism(params.p)
                .withSalt(params.salt)
                .build(),
        )
        return ByteArray(CredentialCrypto.DEK_SIZE).also { generator.generateBytes(passphrase.toCharArray(), it) }
    }

    /** Rewrites the little-endian int at [offset] of the store file header. */
    private fun rewriteHeaderInt(offset: Int, value: Int) {
        val file = storeFile()
        val bytes = Files.readAllBytes(file)
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
        bytes[offset + 2] = (value ushr 16).toByte()
        bytes[offset + 3] = (value ushr 24).toByte()
        Files.write(file, bytes)
    }

    private companion object {
        /** The environment variable the passphrase resolver reads. */
        const val PASSPHRASE_ENV = "PIPELINE_STORE_PASSPHRASE"

        /** The offset of the memory cost in the header: magic (4) and version (2) precede it. */
        const val M_OFFSET = 6

        /** The offset of the iteration count in the header, right after the memory cost. */
        const val T_OFFSET = 10
    }
}
