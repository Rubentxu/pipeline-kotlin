package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.SecretStoreTamperException
import dev.rubentxu.pipeline.v2.credentials.local.LocalSecretStore.StoreHeader
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The verdict over the encoded header of a store file.
 *
 * A valid verdict carries the header the bytes describe. An invalid one
 * carries the wording of the refusal and nothing else: no salt, no wrapped
 * key and no secret byte is ever copied into it. Absence is not an invalid
 * verdict: whether a store file exists is a fact the caller already holds.
 */
internal sealed interface DecodedHeader {

    /** The bytes are the header of a store this version can open. */
    data class Valid(val header: StoreHeader) : DecodedHeader

    /** The bytes are not such a header; [reason] is the refusal's wording. */
    data class Invalid(val reason: String) : DecodedHeader
}

/**
 * Decodes the encoded header of a store file into the internal header.
 *
 * This is the one place that confines the magic, the version values, the
 * order of the fields and the admissible KDF range to the border: encoded
 * bytes go in, a [DecodedHeader] comes out, and nothing in between throws.
 * The persisted KDF parameters are validated here, against the floor and
 * against the admissible maximum: a header outside that range is invalid
 * and never reaches a derivation. The caller raises the refusal the
 * verdict carries.
 */
internal object SecretEnvelope {

    /**
     * The header the encoded store bytes carry.
     *
     * @param bytes the encoded bytes of the store file
     * @return [DecodedHeader.Valid] with the header, or
     *   [DecodedHeader.Invalid] with the wording of the refusal when the
     *   bytes are shorter than a header, their magic is not the store's,
     *   their version is one the store does not know, or their persisted
     *   KDF parameters are outside the admissible range
     */
    fun decode(bytes: ByteArray): DecodedHeader {
        if (bytes.size < StoreCodec.HEADER_SIZE) {
            return DecodedHeader.Invalid("Store file is shorter than its header")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        if (!magic.contentEquals(StoreCodec.magic())) {
            return DecodedHeader.Invalid("Invalid store magic")
        }
        val version = buf.short
        if (version != StoreCodec.VERSION_LEGACY && version != StoreCodec.VERSION_CURRENT) {
            return DecodedHeader.Invalid("Unsupported store version: $version")
        }
        val m = buf.int
        val t = buf.int
        val p = buf.int
        val salt = ByteArray(StoreCodec.SALT_SIZE)
        buf.get(salt)
        val wrappedDek = ByteArray(CredentialCrypto.WRAPPED_DEK_SIZE)
        buf.get(wrappedDek)
        val persisted = KdfParams(m, t, p, salt)
        if (persisted.isBelowCurrentFloor()) {
            return DecodedHeader.Invalid(
                "the persisted KDF parameters are below the minimum: " +
                    "m=$m KiB, t=$t, p=$p asks for less work than the floor allows; the store is refused",
            )
        }
        if (persisted.isAboveAdmissibleMaximum()) {
            return DecodedHeader.Invalid(
                "the persisted KDF parameters exceed the admissible maximum: " +
                    "m=$m KiB, t=$t, p=$p asks for more work than a header may demand; the store is refused",
            )
        }
        return DecodedHeader.Valid(StoreHeader(magic, version, m, t, p, salt, wrappedDek))
    }
}

/**
 * The header of this verdict, or the refusal it carries.
 *
 * The border asks for the header and raises the tamper refusal with the
 * verdict's wording, so every caller refuses in the same words.
 *
 * @return the header of a [DecodedHeader.Valid] verdict
 * @throws SecretStoreTamperException with the reason of an
 *   [DecodedHeader.Invalid] verdict
 */
internal fun DecodedHeader.headerOrRefuse(): StoreHeader = when (this) {
    is DecodedHeader.Valid -> header
    is DecodedHeader.Invalid -> throw SecretStoreTamperException(reason)
}
