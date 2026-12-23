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
 * byte-addressed projection an explicit budget apart from the default, or a
 * resume cursor, asks for: a byte cursor names one stream, and that
 * addressing keeps its documented channel order. The neighbouring cases
 * below pin that boundary, and the one where the explicit budget is the
 * default itself.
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
    fun `an explicit budget equal to the default keeps the observed first page`() {
        writeInterleaved()

        val byDefault = console()
        val explicit = console("--max-bytes", ConsoleReadService.DEFAULT_PAGE_BYTES.toString())

        assertEquals(0, byDefault.exit, "stderr: ${byDefault.stderr}")
        assertEquals(0, explicit.exit, "stderr: ${explicit.stderr}")
        assertEquals(byDefault.stdout, explicit.stdout)
        assertEquals("O1\nE1\nO2\nE2\n", explicit.stdout)
        assertTrue(explicit.stderr.isEmpty(), "stderr: ${explicit.stderr}")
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
