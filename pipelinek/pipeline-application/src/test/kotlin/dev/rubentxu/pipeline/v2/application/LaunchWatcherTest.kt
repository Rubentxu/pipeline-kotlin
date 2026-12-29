package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * The watcher of a child's output, byte by byte.
 *
 * ## The guarantee under trial
 *
 * That a receipt line survives ANY fragmentation of the child's stdout:
 * the port delivers bounded byte windows and a window may end inside a
 * multi-byte UTF-8 sequence, inside the line or right at its LF. The
 * watcher assembles BYTES up to a complete line (bounded by the limit it
 * declares) and decodes only then, so accents and emoji arrive intact.
 * A line over the limit is dropped whole — its suffix is never read as a
 * line — and the line after its LF is read normally. Stderr never becomes
 * a receipt: it goes to the operator's log as the bytes it was.
 *
 * ## The capacity this serves
 *
 * A launched child that owns itself must be believed with the identity it
 * printed. Corrupting one character of the reason or the path would make
 * a producer-written receipt unreadable or wrong, and refusing a run that
 * owns itself is a refused service.
 */
class LaunchWatcherTest {

    private fun refusedLine(reason: String): ByteArray =
        LaunchReceipt.encode(
            LaunchReceipt.refused(
                correlationId = CorrelationId("corr-1"),
                reason = reason,
                startedAtMs = 1700L,
            ),
        ).toByteArray(StandardCharsets.UTF_8)

    private fun assertRefused(watcher: LaunchWatcher, reason: String, context: String) {
        val receipt = assertInstanceOf(
            LaunchWatcher.Wait.Receipt::class.java,
            watcher.await(1_000),
            context,
        )
        assertEquals(ServiceLaunchReceipt.Refused(reason), receipt.receipt, context)
    }

    @Test
    fun `every byte cut of a receipt line with accents and emoji keeps the reason exact`() {
        val reason = "la sesión caducó 🚀 y el niño 👩‍💻 perdió la señal"
        val line = refusedLine(reason)
        // Every cut position, including inside each multi-byte sequence,
        // just before the LF and just after it (empty second fragment).
        for (cut in 0..line.size) {
            val watcher = LaunchWatcher(null)
            runBlocking {
                watcher.append(OutputChunk.stdout(line.copyOfRange(0, cut)))
                watcher.append(OutputChunk.stdout(line.copyOfRange(cut, line.size)))
            }
            assertRefused(watcher, reason, "cut at byte $cut of ${line.size}")
        }
    }

    @Test
    fun `a receipt delivered one byte per chunk keeps the reason exact`() {
        val reason = "recepción ñandú 🦆 — señal cortada"
        val line = refusedLine(reason)
        val watcher = LaunchWatcher(null)
        runBlocking {
            for (byte in line) {
                watcher.append(OutputChunk.stdout(byteArrayOf(byte)))
            }
        }
        assertRefused(watcher, reason, "byte-at-a-time delivery")
    }

    @Test
    fun `two lines in one block read past the noise line to the receipt`() {
        val reason = "arranque 🚀"
        val block = "calentando motores ñ\n".toByteArray(StandardCharsets.UTF_8) +
            refusedLine(reason) +
            "salida posterior\n".toByteArray(StandardCharsets.UTF_8)
        val watcher = LaunchWatcher(null)
        runBlocking { watcher.append(OutputChunk.stdout(block)) }
        assertRefused(watcher, reason, "noise line and receipt in a single block")
    }

    @Test
    fun `an incomplete tail is not read until its LF arrives`() {
        val reason = "cola incompleta 🧭"
        val line = refusedLine(reason)
        val watcher = LaunchWatcher(null)
        runBlocking {
            watcher.append(OutputChunk.stdout(line.copyOf(line.size - 1)))
        }
        assertEquals(
            LaunchWatcher.Wait.TimedOut,
            watcher.await(50),
            "without its LF the line is a tail, not a receipt",
        )
        runBlocking { watcher.append(OutputChunk.stdout(byteArrayOf('\n'.code.toByte()))) }
        assertRefused(watcher, reason, "the LF completes the tail")
    }

    @Test
    fun `stderr is kept apart from the receipt and reaches the log as its own bytes`(@TempDir root: Path) {
        val log = root.resolve("child.log")
        val reason = "por stdout 🛫"
        val line = refusedLine(reason)
        val fakeReceipt = refusedLine("por stderr")
        val stderrTail = "error ñ\n".toByteArray(StandardCharsets.UTF_8)
        val watcher = LaunchWatcher(log)
        val cut = line.size - 3
        runBlocking {
            watcher.append(OutputChunk.stderr(fakeReceipt))
            watcher.append(OutputChunk.stdout(line.copyOfRange(0, cut)))
            watcher.append(OutputChunk.stderr(stderrTail))
            watcher.append(OutputChunk.stdout(line.copyOfRange(cut, line.size)))
        }
        assertRefused(watcher, reason, "only stdout can carry the receipt")
        assertEquals(
            (fakeReceipt + stderrTail).toList(),
            Files.readAllBytes(log).toList(),
            "stderr reaches the operator's log byte for byte, in order",
        )
    }

    @Test
    fun `a line exactly at the limit is read and a line over it is dropped whole`() {
        val emptyReasonSize = refusedLine("").size - 1
        val atLimitReason = "x".repeat(WATCHER_LINE_LIMIT_BYTES - emptyReasonSize)
        val atLimit = refusedLine(atLimitReason)
        assertEquals(WATCHER_LINE_LIMIT_BYTES + 1, atLimit.size, "line bytes plus its LF")
        val atLimitWatcher = LaunchWatcher(null)
        runBlocking { atLimitWatcher.append(OutputChunk.stdout(atLimit)) }
        assertRefused(atLimitWatcher, atLimitReason, "a line at the limit is a line")

        val overLimitReason = "y".repeat(WATCHER_LINE_LIMIT_BYTES - emptyReasonSize + 1)
        val overLimitWatcher = LaunchWatcher(null)
        runBlocking { overLimitWatcher.append(OutputChunk.stdout(refusedLine(overLimitReason))) }
        assertEquals(
            LaunchWatcher.Wait.TimedOut,
            overLimitWatcher.await(50),
            "a line over the limit is dropped, never read",
        )
    }

    @Test
    fun `the suffix of an oversized line is never read as a receipt`() {
        val watcher = LaunchWatcher(null)
        runBlocking {
            watcher.append(OutputChunk.stdout(ByteArray(WATCHER_LINE_LIMIT_BYTES + 1) { 'a'.code.toByte() }))
            // The receipt bytes continue the oversized line: accepting them
            // would read a fragment as if it were a line of its own.
            watcher.append(OutputChunk.stdout(refusedLine("suffix-not-a-line")))
        }
        assertEquals(
            LaunchWatcher.Wait.TimedOut,
            watcher.await(50),
            "no suffix after an overflow is accepted as a line",
        )
        val reason = "después del desborde ✅"
        runBlocking { watcher.append(OutputChunk.stdout(refusedLine(reason))) }
        assertRefused(watcher, reason, "the line after the oversized one is read normally")
    }

    private companion object {
        /** The biggest line the watcher assembles, in bytes without its LF. */
        const val WATCHER_LINE_LIMIT_BYTES: Int = 64 * 1024
    }
}
