package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat

class VerifiedRetainedInputStreamTest {

    /** The bound of a read that asks for the end of the content, so a read that never ends fails instead of waiting. */
    private companion object {
        const val MAX_READS = 10_000
    }

    private class TrackingInputStream(private val delegate: InputStream) : InputStream() {
        var closed = false
            private set

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    @Test
    fun `reads large incremental content in small chunks without buffering all in memory and closes at EOF`() {
        val totalSize = 512 * 1024L
        val chunkSize = 1024
        val digest = MessageDigest.getInstance("SHA-256")
        val pattern = ByteArray(chunkSize) { (it % 251).toByte() }
        var remaining = totalSize
        while (remaining > 0) {
            val len = minOf(chunkSize.toLong(), remaining).toInt()
            digest.update(pattern, 0, len)
            remaining -= len
        }
        val expectedSha = HexFormat.of().formatHex(digest.digest())

        var produced = 0L
        var sourceClosed = false
        val syntheticSource = object : InputStream() {
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (produced >= totalSize) return -1
                val step = minOf(len.toLong(), minOf(777L, totalSize - produced)).toInt()
                for (i in 0 until step) {
                    b[off + i] = pattern[((produced + i) % chunkSize).toInt()]
                }
                produced += step
                return step
            }

            override fun close() {
                sourceClosed = true
            }
        }

        val stream = VerifiedRetainedInputStream(syntheticSource, totalSize, expectedSha)
        val buffer = ByteArray(513)
        var readTotal = 0L
        var reads = 0
        stream.use {
            while (reads < MAX_READS) {
                val n = it.read(buffer)
                if (n < 0) break
                readTotal += n
                reads++
            }
            assertEquals(-1, it.read(), "the read does not report the end of the content")
        }
        assertEquals(totalSize, readTotal)
        assertTrue(sourceClosed)
    }

    @Test
    fun `empty retained stream verifies empty digest and closes source`() {
        val source = TrackingInputStream(ByteArrayInputStream(ByteArray(0)))
        val stream = VerifiedRetainedInputStream(source, 0L, Sha256.ofBytes(ByteArray(0)))
        assertEquals(-1, stream.read())
        assertTrue(source.closed)
        stream.close()
    }

    @Test
    fun `early close releases source and rejects subsequent reads`() {
        val payload = "abcdef".toByteArray()
        val source = TrackingInputStream(ByteArrayInputStream(payload))
        val stream = VerifiedRetainedInputStream(source, payload.size.toLong(), Sha256.ofBytes(payload))
        assertEquals('a'.code, stream.read())
        stream.close()
        assertTrue(source.closed)
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `read failure closes underlying source and propagates`() {
        var sourceClosed = false
        val failingSource = object : InputStream() {
            override fun read(): Int = throw IOException("disk failure")
            override fun close() {
                sourceClosed = true
            }
        }
        val stream = VerifiedRetainedInputStream(failingSource, 4L, Sha256.ofText("abcd"))
        assertThrows(IOException::class.java) { stream.read(ByteArray(4)) }
        assertTrue(sourceClosed)
    }

    @Test
    fun `digest mismatch truncated and oversized streams fail and close source`() {
        val payload = "hello".toByteArray()

        val badDigestSource = TrackingInputStream(ByteArrayInputStream(payload))
        val badDigestStream = VerifiedRetainedInputStream(badDigestSource, 5L, Sha256.ofText("other"))
        assertThrows(IOException::class.java) { badDigestStream.readBytes() }
        assertTrue(badDigestSource.closed)

        val shortSource = TrackingInputStream(ByteArrayInputStream("hel".toByteArray()))
        val shortStream = VerifiedRetainedInputStream(shortSource, 5L, Sha256.ofBytes(payload))
        assertThrows(IOException::class.java) { shortStream.readBytes() }
        assertTrue(shortSource.closed)

        val longSource = TrackingInputStream(ByteArrayInputStream("hello!".toByteArray()))
        val longStream = VerifiedRetainedInputStream(longSource, 5L, Sha256.ofBytes(payload))
        assertThrows(IOException::class.java) { longStream.readBytes() }
        assertTrue(longSource.closed)
    }

    @Test
    fun `valid stream delivers exact bytes when read in single byte calls`() {
        val payload = "retained".toByteArray()
        val source = TrackingInputStream(ByteArrayInputStream(payload))
        val stream = VerifiedRetainedInputStream(source, payload.size.toLong(), Sha256.ofBytes(payload))
        val out = ByteArray(payload.size)
        for (i in out.indices) {
            out[i] = stream.read().toByte()
        }
        assertEquals(-1, stream.read())
        assertArrayEquals(payload, out)
        assertTrue(source.closed)
    }

    @Test
    fun `a read that asks for no bytes consumes nothing and reports no bytes, before and after the end`() {
        val payload = "hello".toByteArray()
        val source = TrackingInputStream(ByteArrayInputStream(payload))
        val stream = VerifiedRetainedInputStream(source, payload.size.toLong(), Sha256.ofBytes(payload))
        assertEquals(0, stream.read(ByteArray(4), 0, 0))
        val delivered = ByteArrayOutputStream()
        val buffer = ByteArray(8)
        var reads = 0
        while (reads < MAX_READS) {
            val read = stream.read(buffer, 0, buffer.size)
            if (read < 0) break
            delivered.write(buffer, 0, read)
            reads++
        }
        assertArrayEquals(payload, delivered.toByteArray())
        assertEquals(0, stream.read(ByteArray(4), 0, 0))
    }

    @Test
    fun `a read that spans the end of the content hands out only the bytes it holds`() {
        val source = TrackingInputStream(ByteArrayInputStream("hello!".toByteArray()))
        val stream = VerifiedRetainedInputStream(source, 5L, Sha256.ofText("hello"))
        val buffer = ByteArray(64)
        assertEquals(2, stream.read(buffer, 0, 2))
        assertThrows(IOException::class.java) { stream.read(buffer, 0, 64) }
        assertTrue(source.closed)
    }

    @Test
    fun `a source that yields its bytes in pieces of any size delivers exactly the recorded content`() {
        val payload = "retained-bytes".toByteArray()
        val pieces = intArrayOf(0, 1, 1, 3, 7)
        var served = 0
        var piece = 0
        val source = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                val read = read(one, 0, 1)
                return if (read < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (served >= payload.size) return -1
                val step = minOf(length, pieces[piece % pieces.size]).coerceAtMost(payload.size - served)
                piece++
                if (step == 0) return 0
                payload.copyInto(bytes, offset, served, served + step)
                served += step
                return step
            }
        }
        val stream = VerifiedRetainedInputStream(source, payload.size.toLong(), Sha256.ofBytes(payload))
        val delivered = ByteArrayOutputStream()
        val buffer = ByteArray(4)
        while (true) {
            val read = stream.read(buffer, 0, buffer.size)
            if (read < 0) break
            delivered.write(buffer, 0, read)
        }
        assertArrayEquals(payload, delivered.toByteArray())
    }

    @Test
    fun `a source that cannot be released does not hide the failure of the read`() {
        val source = object : InputStream() {
            override fun read(): Int = throw IOException("the disk failed")
            override fun close(): Unit = throw IOException("the handle could not be released")
        }
        val stream = VerifiedRetainedInputStream(source, 4L, Sha256.ofText("abcd"))

        val failure = assertThrows(IOException::class.java) { stream.read(ByteArray(4)) }

        assertEquals("the disk failed", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertEquals("the handle could not be released", failure.suppressed.first().message)
    }
}
