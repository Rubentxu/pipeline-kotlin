package dev.rubentxu.pipeline.v2.credentials.local

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [KdfParams] is the value the store header persists and the derivation
 * consumes: what the header writes is what derives the key.
 *
 * The floor is the smallest admissible work. Parameters below it are
 * detected here and refused where a header is read and where a key is
 * derived; they are never silently strengthened, because deriving at
 * strengthened parameters would produce a different key than the one the
 * data key was wrapped under. Above the admissible maximum the same
 * refusal applies, so a persisted header cannot demand an unbounded
 * allocation or pass count from whoever opens the store.
 *
 * This class only compares values. It owns no file, no clock and no
 * rewriting of a store: persisting stronger parameters is a writer that
 * publishes a new header, not something a read does to the values it read.
 */
class KdfParamsTest {

    @Test
    fun `the OWASP floor is 19456 KiB, 2 iterations, 1 parallelism`() {
        // The floor is the smallest accepted value, not a recommended one. Recording the three
        // numbers as independent assertions catches a partial edit (a typo in m, t or p) rather
        // than letting it pass because the others happen to be right.
        assertEquals(19_456, KdfParams.OWASP_MIN.m, "memory in KiB")
        assertEquals(2, KdfParams.OWASP_MIN.t, "iterations")
        assertEquals(1, KdfParams.OWASP_MIN.p, "parallelism")
    }

    @Test
    fun `params at the floor are not below it`() {
        assertFalse(KdfParams.OWASP_MIN.isBelowCurrentFloor(), "the floor is the floor, not below it")
    }

    @Test
    fun `params below the floor on memory are below the floor`() {
        val lowerMemory = KdfParams(m = 19_456 - 1, t = 2, p = 1, salt = ByteArray(0))

        assertTrue(
            lowerMemory.isBelowCurrentFloor(),
            "one KiB below the memory floor must still be detected",
        )
    }

    @Test
    fun `params below the floor on iterations are below the floor`() {
        val lowerIterations = KdfParams(m = 19_456, t = 1, p = 1, salt = ByteArray(0))

        assertTrue(
            lowerIterations.isBelowCurrentFloor(),
            "one iteration below the floor must still be detected",
        )
    }

    @Test
    fun `params below the floor on parallelism are below the floor`() {
        val lowerParallelism = KdfParams(m = 19_456, t = 2, p = 0, salt = ByteArray(0))

        assertTrue(
            lowerParallelism.isBelowCurrentFloor(),
            "parallelism zero is below the floor of 1",
        )
    }

    @Test
    fun `params above the floor are not below it`() {
        val stronger = KdfParams(m = 32_768, t = 3, p = 4, salt = ByteArray(0))

        assertFalse(stronger.isBelowCurrentFloor(), "more than the floor is not below it")
    }

    @Test
    fun `params at the admissible maximum are not above it`() {
        val atMaximum = KdfParams(
            m = KdfParams.MAX_M,
            t = KdfParams.MAX_T,
            p = KdfParams.MAX_P,
            salt = ByteArray(0),
        )

        assertFalse(atMaximum.isAboveAdmissibleMaximum(), "the maximum itself is admissible")
    }

    @Test
    fun `params above the admissible maximum are above it`() {
        val aboveMemory = KdfParams(m = KdfParams.MAX_M + 1, t = 2, p = 1, salt = ByteArray(0))
        val aboveIterations = KdfParams(m = 19_456, t = KdfParams.MAX_T + 1, p = 1, salt = ByteArray(0))
        val aboveParallelism = KdfParams(m = 19_456, t = 2, p = KdfParams.MAX_P + 1, salt = ByteArray(0))

        assertTrue(aboveMemory.isAboveAdmissibleMaximum(), "one KiB above the maximum must be detected")
        assertTrue(aboveIterations.isAboveAdmissibleMaximum(), "one iteration above the maximum must be detected")
        assertTrue(aboveParallelism.isAboveAdmissibleMaximum(), "one lane above the maximum must be detected")
    }

    @Test
    fun `equals compares the salt byte-by-byte, not by reference`() {
        val a = KdfParams(19_456, 2, 1, salt = byteArrayOf(1, 2, 3))
        val b = KdfParams(19_456, 2, 1, salt = byteArrayOf(1, 2, 3))
        val c = KdfParams(19_456, 2, 1, salt = byteArrayOf(1, 2, 4))

        // Two ByteArray instances with the same contents are equal but not the same instance;
        // without contentEquals, the data class' generated equals would compare references.
        assertNotEquals(a.salt, b.salt, "sanity: the two salts are not the same object")
        assertEquals(a, b, "KdfParams.equals must compare salts by content")
        assertNotEquals(a, c, "one byte of difference in the salt is enough to make them unequal")
    }

    @Test
    fun `hashCode uses contentHashCode on the salt, so equal params hash equally`() {
        val a = KdfParams(19_456, 2, 1, salt = byteArrayOf(7, 8, 9))
        val b = KdfParams(19_456, 2, 1, salt = byteArrayOf(7, 8, 9))

        assertEquals(
            a.hashCode(),
            b.hashCode(),
            "two equal KdfParams must hash the same; otherwise a HashMap lookup after a " +
                "round-trip would miss",
        )
    }
}
