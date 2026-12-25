package dev.rubentxu.pipeline.v2.credentials.local

/**
 * The Argon2id parameters a store derives its key-encryption key with.
 *
 * The header of the store file persists these values, salt included, and
 * the derivation consumes exactly what the header persisted: what is
 * written is what is used. A store published with the floor values above
 * therefore derives at the floor, and a store published with stronger
 * values derives at those stronger values.
 *
 * The floor is a minimum, not a default to fall back to. Parameters below
 * it are refused where they are read from a header and where a key is
 * derived, never silently strengthened: strengthening them in secret
 * would derive a different key than the one the stored key was wrapped
 * under, and the refusal says what is wrong instead of blaming the
 * passphrase. Above the admissible maximum the same refusal applies,
 * because a header that asks for an unbounded allocation or an unbounded
 * number of passes makes opening the store cost whatever the header
 * says, which is work no operator asked for.
 *
 * @property m the memory cost, in KiB
 * @property t the iteration count
 * @property p the parallelism
 * @property salt the salt the derivation runs over
 */
data class KdfParams(
    val m: Int,
    val t: Int,
    val p: Int,
    val salt: ByteArray,
) {
    companion object {
        /** The smallest admissible parameters: 19456 KiB, 2 iterations, 1 parallelism. */
        val OWASP_MIN = KdfParams(
            m = CredentialCrypto.OWASP_M,
            t = CredentialCrypto.OWASP_T,
            p = CredentialCrypto.OWASP_P,
            salt = ByteArray(0),
        )

        /** The largest memory cost a persisted header may ask for, in KiB. */
        const val MAX_M = 262_144

        /** The largest iteration count a persisted header may ask for. */
        const val MAX_T = 16

        /** The largest parallelism a persisted header may ask for. */
        const val MAX_P = 16
    }

    /**
     * Whether these parameters ask for less work than the floor allows.
     *
     * @return true when any of the three costs is below its floor
     */
    fun isBelowCurrentFloor(): Boolean =
        m < OWASP_MIN.m || t < OWASP_MIN.t || p < OWASP_MIN.p

    /**
     * Whether these parameters exceed the admissible maximum.
     *
     * @return true when any of the three costs is above its maximum
     */
    fun isAboveAdmissibleMaximum(): Boolean =
        m > MAX_M || t > MAX_T || p > MAX_P

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as KdfParams
        return m == other.m && t == other.t && p == other.p && salt.contentEquals(other.salt)
    }

    override fun hashCode(): Int {
        var result = m
        result = 31 * result + t
        result = 31 * result + p
        result = 31 * result + salt.contentHashCode()
        return result
    }
}
