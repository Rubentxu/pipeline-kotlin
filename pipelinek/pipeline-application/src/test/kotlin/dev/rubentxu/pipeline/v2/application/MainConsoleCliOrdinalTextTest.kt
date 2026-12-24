package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.output.OutputChannel
import dev.rubentxu.pipeline.v2.output.OutputStreamAddress
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import dev.rubentxu.pipeline.v2.runtime.durable.OutputPlaneProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path

/**
 * The default text console is the observation order a terminal showed.
 *
 * ## The guarantee
 *
 * A step that writes stdout, stderr, stdout, stderr leaves a default
 * `pipelinek console` text in that order. Grouping every stdout byte before
 * every stderr byte moves lines against the sequence the kernel interleaved,
 * and a reader diffing the console against the process's own terminal output
 * sees a difference that is not in the bytes but in their order.
 *
 * ## Why this instrument
 *
 * The real SegmentOutputStore on a temp control root, written through its
 * append port and framed in append order, read back through the shipped
 * [MainConsoleCli] verb with its own streams. Nothing here touches a
 * subprocess or a clock.
 *
 * ## What this does not detect
 *
 * The per-frame and follow paths (already in observation order), and the
 * byte-addressed projection an explicit budget — at any value, the default
 * included — or a resume cursor, asks for: a byte cursor names one stream,
 * and that addressing keeps its documented channel order. The neighbouring
 * cases below pin that boundary, including above the default page size,
 * where honouring the budget and streaming the whole operation visibly
 * diverge.
 */
class MainConsoleCliOrdinalTextTest {

    @TempDir
    lateinit var control: Path

    private val runId = "run-967"
    private val opId = "run-967-s0-0"

    private val stdout: OutputStreamId =
        OutputStreamAddress.of(runId, opId, OutputChannel.STDOUT).stream
    private val stderr: OutputStreamId =
        OutputStreamAddress.of(runId, opId, OutputChannel.STDERR).stream

    private fun writeInterleaved() {
        val store = OutputPlaneProvider.storeForWriting(control)
        val index = store.frameIndex()
        index.declareStream(stdout, OutputChannel.STDOUT)
        index.declareStream(stderr, OutputChannel.STDERR)
        for ((stream, channel, text) in listOf(
            Triple(stdout, OutputChannel.STDOUT, "O1\n"),
            Triple(stderr, OutputChannel.STDERR, "E1\n"),
            Triple(stdout, OutputChannel.STDOUT, "O2\n"),
            Triple(stderr, OutputChannel.STDERR, "E2\n"),
        )) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val reservation = store.open(stream).reserve(bytes.size)
            val from = reservation.base
            reservation.write(bytes)
            reservation.commit()
            index.append(stream, channel, from, from + bytes.size)
        }
        OutputPlaneProvider.forget(control)
    }

    /**
     * stdout 40_000 `O`, stderr 40_000 `E`, stdout 40_000 `O`, in that
     * observation order: 120_000 bytes in all, beyond one default page.
     * Observation order reads `O*40000 E*40000 O*40000`; the byte-addressed
     * channel order reads `O*80000 E*40000`.
     */
    private fun writeLargeInterleaved() {
        val store = OutputPlaneProvider.storeForWriting(control)
        val index = store.frameIndex()
        index.declareStream(stdout, OutputChannel.STDOUT)
        index.declareStream(stderr, OutputChannel.STDERR)
        for ((stream, channel, byte) in listOf(
            Triple(stdout, OutputChannel.STDOUT, 'O'),
            Triple(stderr, OutputChannel.STDERR, 'E'),
            Triple(stdout, OutputChannel.STDOUT, 'O'),
        )) {
            val bytes = ByteArray(40_000) { byte.code.toByte() }
            val reservation = store.open(stream).reserve(bytes.size)
            val from = reservation.base
            reservation.write(bytes)
            reservation.commit()
            index.append(stream, channel, from, from + bytes.size)
        }
        OutputPlaneProvider.forget(control)
    }

    private data class ConsoleRun(val exit: Int, val stdout: String, val stderr: String)

    private fun console(vararg extra: String): ConsoleRun {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = MainConsoleCli.main(
            arrayOf("--control-dir", control.toString(), runId, opId, *extra),
            PrintStream(out, true, Charsets.UTF_8.name()),
            PrintStream(err, true, Charsets.UTF_8.name()),
        )
        return ConsoleRun(
            exit,
            out.toString(Charsets.UTF_8.name()),
            err.toString(Charsets.UTF_8.name()),
        )
    }

    @Test
    fun `the default text console keeps the observed interleaving`() {
        writeInterleaved()

        val run = console()

        assertEquals(0, run.exit, "stderr: ${run.stderr}")
        assertEquals("O1\nE1\nO2\nE2\n", run.stdout)
    }

    @Test
    fun `an explicit byte budget keeps the byte-addressed first page`() {
        writeInterleaved()

        val run = console("--max-bytes", "4")

        assertEquals(0, run.exit, "stderr: ${run.stderr}")
        assertEquals("O1\nO", run.stdout)
        assertTrue(run.stderr.contains("out-cursor-v1:"), "stderr: ${run.stderr}")
    }

    @Test
    fun `an explicit budget equal to the default keeps the byte-addressed page`() {
        writeInterleaved()

        val explicit = console("--max-bytes", ConsoleReadService.DEFAULT_PAGE_BYTES.toString())

        assertEquals(0, explicit.exit, "stderr: ${explicit.stderr}")
        // The whole transcript fits in one default page, so there is no
        // continuation; the order is still the byte-addressed channel order
        // every explicit budget gets, not the observation order the omitted
        // budget streams.
        assertEquals("O1\nO2\nE1\nE2\n", explicit.stdout)
        assertTrue(explicit.stderr.isEmpty(), "stderr: ${explicit.stderr}")
    }

    @Test
    fun `above one default page the omitted budget streams the whole operation`() {
        writeLargeInterleaved()

        val run = console()

        assertEquals(0, run.exit, "stderr: ${run.stderr}")
        assertEquals("O".repeat(40_000) + "E".repeat(40_000) + "O".repeat(40_000), run.stdout)
        assertEquals(120_000, run.stdout.length)
        assertTrue(run.stderr.isEmpty(), "stderr: ${run.stderr}")
    }

    @Test
    fun `above one default page an explicit budget equal to the default is honoured and resumable`() {
        writeLargeInterleaved()

        val first = console("--max-bytes", ConsoleReadService.DEFAULT_PAGE_BYTES.toString())

        assertEquals(0, first.exit, "stderr: ${first.stderr}")
        assertEquals(ConsoleReadService.DEFAULT_PAGE_BYTES, first.stdout.length)
        assertEquals("O".repeat(ConsoleReadService.DEFAULT_PAGE_BYTES), first.stdout)
        assertTrue(
            first.stderr.contains("out-cursor-v1:"),
            "a page stopped by the budget must name where to resume: ${first.stderr}",
        )

        val resumed = console(
            "--max-bytes", ConsoleReadService.DEFAULT_PAGE_BYTES.toString(),
            "--after-cursor", first.stderr.trim(),
        )

        assertEquals(0, resumed.exit, "stderr: ${resumed.stderr}")
        assertEquals("O".repeat(80_000 - ConsoleReadService.DEFAULT_PAGE_BYTES) + "E".repeat(40_000), resumed.stdout)
        assertTrue(resumed.stderr.isEmpty(), "stderr: ${resumed.stderr}")
        assertEquals(
            "O".repeat(80_000) + "E".repeat(40_000),
            first.stdout + resumed.stdout,
        )
    }

    @Test
    fun `above one default page a smaller explicit budget bounds the page and names the cursor`() {
        writeLargeInterleaved()

        val run = console("--max-bytes", "1000")

        assertEquals(0, run.exit, "stderr: ${run.stderr}")
        assertEquals("O".repeat(1000), run.stdout)
        assertTrue(run.stderr.contains("out-cursor-v1:"), "stderr: ${run.stderr}")
    }

    @Test
    fun `above one default page a larger explicit budget bounds the page and names the cursor`() {
        writeLargeInterleaved()

        val run = console("--max-bytes", "100000")

        assertEquals(0, run.exit, "stderr: ${run.stderr}")
        // The budget would run out inside the stderr channel, so the page
        // stops at the stdout boundary instead of ending mid-channel: every
        // byte returned is within the budget, and the cursor resumes with
        // the rest of the transcript in channel order.
        assertEquals("O".repeat(80_000), run.stdout)
        assertTrue(run.stderr.contains("out-cursor-v1:"), "stderr: ${run.stderr}")

        val resumed = console("--max-bytes", "100000", "--after-cursor", run.stderr.trim())

        assertEquals(0, resumed.exit, "stderr: ${resumed.stderr}")
        assertEquals("E".repeat(40_000), resumed.stdout)
        assertTrue(resumed.stderr.isEmpty(), "stderr: ${resumed.stderr}")
    }

    @Test
    fun `a budget consumed exactly at a channel boundary still names the continuation`() {
        writeLargeInterleaved()

        val first = console("--max-bytes", "80000")

        assertEquals(0, first.exit, "stderr: ${first.stderr}")
        assertEquals("O".repeat(80_000), first.stdout)
        assertTrue(
            first.stderr.contains("out-cursor-v1:"),
            "a page that stopped at the budget must not claim the committed end while stderr is unread: ${first.stderr}",
        )

        val resumed = console("--max-bytes", "80000", "--after-cursor", first.stderr.trim())

        assertEquals(0, resumed.exit, "stderr: ${resumed.stderr}")
        assertEquals("E".repeat(40_000), resumed.stdout)
        assertTrue(resumed.stderr.isEmpty(), "stderr: ${resumed.stderr}")
    }

    @Test
    fun `an unknown operation is refused, never an empty success`() {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = MainConsoleCli.main(
            arrayOf("--control-dir", control.toString(), runId, "run-967-nope-0"),
            PrintStream(out, true, Charsets.UTF_8.name()),
            PrintStream(err, true, Charsets.UTF_8.name()),
        )

        assertTrue(exit != 0, "an absent operation must not answer success")
        assertEquals("", out.toString(Charsets.UTF_8.name()))
        assertTrue(
            err.toString(Charsets.UTF_8.name()).contains("console-refused:"),
            "stderr: ${err.toString(Charsets.UTF_8.name())}",
        )
    }
}
