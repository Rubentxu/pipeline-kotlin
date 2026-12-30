package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * The charging law of [BoundedCopier], exercised without the archive around it.
 *
 * The copier's promises are that a copy at a ceiling is retained whole and digested
 * exactly, that the byte past a ceiling is refused before it lands, and that no
 * failure — refusal, unread source or unwritable destination — leaves a partial copy
 * behind for a receipt to name by mistake.
 */
class BoundedCopierTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `exactly the per-file ceiling is retained and digested`() {
        val expected = ByteArray(100) { 'a'.code.toByte() }
        val dest = tempDir.resolve("exact.bin")

        val copied = BoundedCopier.copyStreamBounded(
            ByteArrayInputStream(expected), dest, 100L, 1_000_000L, 1_000_000L, "exact.txt",
        )

        assertEquals(100L, copied.size)
        assertEquals(Sha256.ofBytes(expected), copied.sha256)
        assertTrue(Files.readAllBytes(dest).contentEquals(expected))
    }

    @Test
    fun `one byte past the per-file ceiling is refused and retains nothing`() {
        val dest = tempDir.resolve("over-per-file.bin")

        val failure = assertThrows(ArchiveBudgetRefusal::class.java) {
            BoundedCopier.copyStreamBounded(
                ByteArrayInputStream(ByteArray(101) { 'a'.code.toByte() }),
                dest, 100L, 1_000_000L, 1_000_000L, "over.txt",
            )
        }

        val message = requireNotNull(failure.message)
        assertTrue(message.contains("ceiling of 100"), message)
        assertFalse(Files.exists(dest), "the refused copy is removed before the refusal leaves")
    }

    @Test
    fun `a later chunk that crosses the ceiling discards what earlier chunks retained`() {
        val input = SequenceInputStream(
            ByteArrayInputStream(ByteArray(60) { 'a'.code.toByte() }),
            ByteArrayInputStream(ByteArray(60) { 'b'.code.toByte() }),
        )
        val dest = tempDir.resolve("crossing.bin")

        assertThrows(ArchiveBudgetRefusal::class.java) {
            BoundedCopier.copyStreamBounded(input, dest, 100L, 1_000_000L, 1_000_000L, "crossing.txt")
        }

        assertFalse(Files.exists(dest), "the first chunk's bytes go back with the refused copy")
    }

    @Test
    fun `exactly the remaining total is retained`() {
        val dest = tempDir.resolve("exact-total.bin")

        val copied = BoundedCopier.copyStreamBounded(
            ByteArrayInputStream(ByteArray(150) { 'c'.code.toByte() }),
            dest, 1_000_000L, 500L, 150L, "exact-total.txt",
        )

        assertEquals(150L, copied.size)
    }

    @Test
    fun `one byte past the remaining total is refused as the total ceiling`() {
        val dest = tempDir.resolve("over-total.bin")

        val failure = assertThrows(ArchiveBudgetRefusal::class.java) {
            BoundedCopier.copyStreamBounded(
                ByteArrayInputStream(ByteArray(151) { 'c'.code.toByte() }),
                dest, 1_000_000L, 500L, 150L, "over-total.txt",
            )
        }

        val message = requireNotNull(failure.message)
        assertTrue(message.contains("ceiling of 500"), message)
        assertFalse(Files.exists(dest))
    }

    @Test
    fun `a source that fails mid-copy discards the partial copy`() {
        val dest = tempDir.resolve("unread.bin")

        val failure = assertThrows(IOException::class.java) {
            BoundedCopier.copyStreamBounded(
                FailingStream(emittedBeforeFailure = 50), dest, 1_000_000L, 1_000_000L, 1_000_000L, "unread.txt",
            )
        }

        val message = requireNotNull(failure.message)
        assertTrue(message.contains("mid-copy"), message)
        assertFalse(Files.exists(dest), "bytes retained before the failure are not left behind")
    }

    @Test
    fun `a destination that cannot be created retains nothing`() {
        val blocker = tempDir.resolve("blocker.bin").also { Files.write(it, ByteArray(0)) }
        val dest = blocker.resolve("copy.bin")

        assertThrows(IOException::class.java) {
            BoundedCopier.copyStreamBounded(
                ByteArrayInputStream(ByteArray(3) { 'd'.code.toByte() }),
                dest, 1_000_000L, 1_000_000L, 1_000_000L, "nowhere.txt",
            )
        }

        assertTrue(Files.isRegularFile(blocker), "the refused copy touched nothing around it")
        assertFalse(Files.exists(dest))
    }

    /** Yields [emittedBeforeFailure] bytes, then fails the read. */
    private class FailingStream(private val emittedBeforeFailure: Int) : InputStream() {
        private var emitted = 0

        override fun read(): Int {
            if (emitted >= emittedBeforeFailure) throw IOException("the source failed mid-copy")
            emitted++
            return 'x'.code
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (emitted >= emittedBeforeFailure) throw IOException("the source failed mid-copy")
            val count = minOf(length, emittedBeforeFailure - emitted)
            buffer.fill('x'.code.toByte(), offset, offset + count)
            emitted += count
            return count
        }
    }
}
