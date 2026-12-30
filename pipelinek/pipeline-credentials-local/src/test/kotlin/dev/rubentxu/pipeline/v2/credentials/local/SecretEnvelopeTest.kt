package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreTamperException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.StoreHeader
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * [SecretEnvelope] is the verdict over the encoded header of a store file:
 * the internal header or the refusal out, and no throw in between.
 *
 * The verdict and the published header reader agree case by case, and a
 * refusal never carries a private byte. Absence is never a verdict:
 * whether a store file exists stays the caller's separate fact. Every
 * case is bytes made in memory, and nothing is faked.
 */
class SecretEnvelopeTest {

    private val salt = ByteArray(StoreCodec.SALT_SIZE) { 'S'.code.toByte() }
    private val wrappedDek = ByteArray(CredentialCrypto.WRAPPED_DEK_SIZE) { 'W'.code.toByte() }

    /** The header of [version] with the sentinel salt and wrapped key. */
    private fun header(
        version: Short,
        m: Int = 19_456,
        t: Int = 2,
        p: Int = 1,
    ): StoreHeader = StoreHeader(StoreCodec.magic(), version, m, t, p, salt, wrappedDek)

    /** The encoded bytes of [header], written as a store file carries them. */
    private fun encoded(header: StoreHeader): ByteArray {
        val out = ByteArrayOutputStream()
        StoreCodec.writeHeader(out, header)
        return out.toByteArray()
    }

    private fun assertSameHeader(expected: StoreHeader, actual: StoreHeader) {
        assertArrayEquals(expected.magic, actual.magic, "the magic is the store's")
        assertEquals(expected.version, actual.version, "the version is as written")
        assertEquals(expected.kdfM, actual.kdfM, "the persisted memory is as written")
        assertEquals(expected.kdfT, actual.kdfT, "the persisted iterations are as written")
        assertEquals(expected.kdfP, actual.kdfP, "the persisted parallelism is as written")
        assertArrayEquals(expected.kdfSalt, actual.kdfSalt, "the salt is as written")
        assertArrayEquals(expected.wrappedDek, actual.wrappedDek, "the wrapped key is as written")
    }

    @Test
    fun `a legacy header decodes valid with every field as written`() {
        val written = header(StoreCodec.VERSION_LEGACY)

        val verdict = SecretEnvelope.decode(encoded(written))

        assertTrue(verdict is DecodedHeader.Valid, "a legacy header is a header this store opens; it said: $verdict")
        assertSameHeader(written, (verdict as DecodedHeader.Valid).header)
    }

    @Test
    fun `a current header decodes valid, and the body under it does not change the verdict`() {
        val written = header(StoreCodec.VERSION_CURRENT)
        val bytes = encoded(written) + byteArrayOf(9, 9, 9)

        val verdict = SecretEnvelope.decode(bytes)

        assertTrue(verdict is DecodedHeader.Valid, "the current header is valid whatever body follows it; it said: $verdict")
        assertSameHeader(written, (verdict as DecodedHeader.Valid).header)
    }

    @Test
    fun `exactly one header of bytes is enough`() {
        val bytes = encoded(header(StoreCodec.VERSION_CURRENT))
        assertEquals(StoreCodec.HEADER_SIZE, bytes.size)

        val verdict = SecretEnvelope.decode(bytes)

        assertTrue(verdict is DecodedHeader.Valid, "a header with nothing under it is still a header; it said: $verdict")
    }

    @Test
    fun `the strongest admissible parameters decode valid`() {
        val written = header(
            StoreCodec.VERSION_CURRENT,
            m = KdfParams.MAX_M,
            t = KdfParams.MAX_T,
            p = KdfParams.MAX_P,
        )

        val verdict = SecretEnvelope.decode(encoded(written))

        assertTrue(verdict is DecodedHeader.Valid, "the admissible maximum is admissible; it said: $verdict")
        assertSameHeader(written, (verdict as DecodedHeader.Valid).header)
    }

    // --- The refusal ----------------------------------------------------------

    @Test
    fun `one byte short of a header is invalid`() {
        val bytes = encoded(header(StoreCodec.VERSION_CURRENT)).copyOf(StoreCodec.HEADER_SIZE - 1)

        assertEquals(
            DecodedHeader.Invalid("Store file is shorter than its header"),
            SecretEnvelope.decode(bytes),
            "a file shorter than its header is not a header",
        )
    }

    @Test
    fun `empty bytes are a refusal, never an absence`() {
        assertEquals(
            DecodedHeader.Invalid("Store file is shorter than its header"),
            SecretEnvelope.decode(ByteArray(0)),
        )
    }

    @Test
    fun `a magic that is not the store's is invalid`() {
        val bytes = encoded(header(StoreCodec.VERSION_CURRENT))
        bytes[0] = 0x00

        assertEquals(DecodedHeader.Invalid("Invalid store magic"), SecretEnvelope.decode(bytes))
    }

    @Test
    fun `a version the store does not know is invalid`() {
        val bytes = encoded(header(StoreCodec.VERSION_CURRENT))
        bytes[4] = 0x09

        assertEquals(DecodedHeader.Invalid("Unsupported store version: 9"), SecretEnvelope.decode(bytes))
    }

    @Test
    fun `parameters one step below the floor are invalid`() {
        val bytes = encoded(header(StoreCodec.VERSION_CURRENT, m = 19_455))

        assertEquals(
            DecodedHeader.Invalid(
                "the persisted KDF parameters are below the minimum: " +
                    "m=19455 KiB, t=2, p=1 asks for less work than the floor allows; the store is refused",
            ),
            SecretEnvelope.decode(bytes),
        )
    }

    @Test
    fun `parameters one step above the admissible maximum are invalid`() {
        val bytes = encoded(header(StoreCodec.VERSION_CURRENT, m = KdfParams.MAX_M + 1))

        assertEquals(
            DecodedHeader.Invalid(
                "the persisted KDF parameters exceed the admissible maximum: " +
                    "m=${KdfParams.MAX_M + 1} KiB, t=2, p=1 asks for more work than a header may demand; the store is refused",
            ),
            SecretEnvelope.decode(bytes),
        )
    }

    // --- What a refusal never carries, and agreement with the published reader

    @Test
    fun `no invalid verdict carries a private byte`() {
        val short = encoded(header(StoreCodec.VERSION_CURRENT)).copyOf(StoreCodec.HEADER_SIZE - 1)
        val badMagic = encoded(header(StoreCodec.VERSION_CURRENT)).also { it[0] = 0x00 }
        val badVersion = encoded(header(StoreCodec.VERSION_CURRENT)).also { it[4] = 0x09 }
        val below = encoded(header(StoreCodec.VERSION_CURRENT, m = 19_455))
        val above = encoded(header(StoreCodec.VERSION_CURRENT, m = KdfParams.MAX_M + 1))
        val reasons = listOf(short, badMagic, badVersion, below, above)
            .map { (SecretEnvelope.decode(it) as DecodedHeader.Invalid).reason }

        for (reason in reasons) {
            assertFalse(reason.contains("SSSS"), "the refusal must not carry the salt; it said: $reason")
            assertFalse(reason.contains("WWWW"), "the refusal must not carry the wrapped key; it said: $reason")
        }
    }

    @Test
    fun `the verdict and the published reader agree on every case`() {
        val short = encoded(header(StoreCodec.VERSION_CURRENT)).copyOf(StoreCodec.HEADER_SIZE - 1)
        val badMagic = encoded(header(StoreCodec.VERSION_CURRENT)).also { it[0] = 0x00 }
        val badVersion = encoded(header(StoreCodec.VERSION_CURRENT)).also { it[4] = 0x09 }
        val cases = listOf(
            encoded(header(StoreCodec.VERSION_LEGACY)),
            encoded(header(StoreCodec.VERSION_CURRENT)),
            encoded(
                header(StoreCodec.VERSION_CURRENT, m = KdfParams.MAX_M, t = KdfParams.MAX_T, p = KdfParams.MAX_P),
            ),
            short,
            badMagic,
            badVersion,
            encoded(header(StoreCodec.VERSION_CURRENT, m = 19_455)),
            encoded(header(StoreCodec.VERSION_CURRENT, m = KdfParams.MAX_M + 1)),
        )

        for (bytes in cases) {
            when (val verdict = SecretEnvelope.decode(bytes)) {
                is DecodedHeader.Valid -> assertSameHeader(verdict.header, StoreCodec.readHeader(bytes))
                is DecodedHeader.Invalid -> {
                    val failure = assertThrows<SecretStoreTamperException> { StoreCodec.readHeader(bytes) }
                    assertEquals(verdict.reason, failure.message, "the published refusal keeps the verdict's wording")
                }
            }
        }
    }
}
