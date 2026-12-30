package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The watcher of a child's output.
 *
 * ## What it looks for
 *
 * The receipt of the launch, and nothing else: the child prints it on its
 * standard output, in one line, as soon as it owns itself. The rest of the
 * child's output is the run's own, and the run's facts live in the store.
 *
 * ## Why the lines are assembled, in bytes
 *
 * Because the port delivers the output in CHUNKS, and a line can be split
 * between two of them. A receipt that arrives in halves is a receipt that
 * was never read, and a run that owns itself and is not believed is a run
 * that is refused.
 *
 * The assembly is byte by byte, and decoding waits for a complete line:
 * a chunk boundary may fall inside a multi-byte UTF-8 sequence, and
 * decoding each chunk on its own would corrupt the characters the cut
 * separates. Only a whole line is decoded, once. A line that grows past
 * the limit is dropped whole, together with whatever continues it until
 * its LF: the fragment after an overflow is never read as a line of its
 * own, and the line after that LF is read normally.
 */
internal class LaunchWatcher(
    private val logFile: Path?,
) : ExecutionOutputSink {

    /** What the watcher is waiting for. */
    private val state = AtomicReference<LaunchWatcher.Wait?>(null)

    /** The latch that is released when there is something to say. */
    private val arrived = CountDownLatch(1)

    /** The bytes of the line being assembled. */
    private val buffer = ByteArrayOutputStream()

    /** Whether the line being assembled overflowed and is dropped until its LF. */
    private var discardingOversizedLine = false

    /** The lock that guards the buffer. */
    private val bufferLock = Any()

    override suspend fun append(chunk: OutputChunk) {
        if (chunk.stream == TaskStream.STDERR) {
            writeToLog(chunk.data)
            return
        }
        val lines = synchronized(bufferLock) {
            val found = mutableListOf<String>()
            var offset = 0
            while (offset < chunk.data.size) {
                val newline = indexOfLf(chunk.data, offset)
                if (discardingOversizedLine) {
                    if (newline < 0) {
                        offset = chunk.data.size
                    } else {
                        discardingOversizedLine = false
                        offset = newline + 1
                    }
                    continue
                }
                if (newline < 0) {
                    val segmentSize = chunk.data.size - offset
                    if (buffer.size() + segmentSize > MAX_LINE_BYTES) {
                        buffer.reset()
                        discardingOversizedLine = true
                    } else {
                        buffer.write(chunk.data, offset, segmentSize)
                    }
                    offset = chunk.data.size
                } else {
                    val segmentSize = newline - offset
                    if (buffer.size() + segmentSize > MAX_LINE_BYTES) {
                        buffer.reset()
                    } else {
                        buffer.write(chunk.data, offset, segmentSize)
                        found += String(buffer.toByteArray(), StandardCharsets.UTF_8)
                        buffer.reset()
                    }
                    offset = newline + 1
                }
            }
            found
        }
        for (line in lines) {
            val receipt = parseLaunchReceipt(line) ?: continue
            if (state.compareAndSet(null, LaunchWatcher.Wait.Receipt(receipt))) arrived.countDown()
            return
        }
    }

    /**
     * Writes the child's error output in the operator's log.
     *
     * The log is a convenience and not a guarantee: a log that cannot be
     * written does not stop the run, because the run is not the service's
     * business and the service is not the run's.
     */
    private fun writeToLog(data: ByteArray) {
        val target = logFile ?: return
        try {
            Files.write(
                target,
                data,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            )
        } catch (_: Exception) {
            // Nothing to do: the log is best-effort.
        }
    }

    /**
     * Says that the child is over, when it is over before saying anything.
     */
    fun signalFinished() {
        if (state.compareAndSet(null, LaunchWatcher.Wait.Finished)) arrived.countDown()
    }

    /**
     * Waits for the receipt, for the end of the child, or for the deadline.
     */
    fun await(millis: Long): LaunchWatcher.Wait {
        val got = arrived.await(millis, TimeUnit.MILLISECONDS)
        if (!got) return LaunchWatcher.Wait.TimedOut
        return state.get() ?: LaunchWatcher.Wait.Finished
    }

    /**
     * The four things the watcher can be waiting for.
     */
    sealed interface Wait {
        /** The receipt arrived. */
        data class Receipt(val receipt: ServiceLaunchReceipt) : Wait

        /** The child ended without saying anything. */
        data object Finished : Wait

        /** The deadline went by. */
        data object TimedOut : Wait
    }

    private companion object {

        /** The biggest line the watcher is willing to assemble, in bytes without its LF. */
        const val MAX_LINE_BYTES: Int = 64 * 1024

        /** The offset of the first LF in [data] at or after [from], or -1 when there is none. */
        fun indexOfLf(data: ByteArray, from: Int): Int {
            for (index in from until data.size) {
                if (data[index] == '\n'.code.toByte()) return index
            }
            return -1
        }

        /**
         * The receipt [line] carries, or null when it carries none.
         *
         * A line that is not JSON, or that is JSON of another schema, is
         * not a receipt: the child's output holds more than one document
         * and only one of them is about the launch. A line that claims the
         * receipt schema but is not a receipt the producer writes is
         * [ServiceLaunchReceipt.Invalid]: the launch is refused on it
         * instead of waiting for a receipt that will not come.
         *
         * The reading itself is the producer's own [LaunchReceipt.decode],
         * so the shape written and the shape believed cannot drift apart.
         */
        fun parseLaunchReceipt(line: String): ServiceLaunchReceipt? =
            when (val decoded = LaunchReceipt.decode(line)) {
                LaunchReceiptDecode.NotAReceipt -> null
                LaunchReceiptDecode.InvalidReceipt -> ServiceLaunchReceipt.Invalid
                is LaunchReceiptDecode.Receipt -> decoded.receipt.toServiceReceipt()
            }

        /** This receipt as the watcher carries it, by the status it names. */
        fun LaunchReceipt.toServiceReceipt(): ServiceLaunchReceipt = when (val status = this.status) {
            is LaunchStatus.Launched -> ServiceLaunchReceipt.Launched(runId, correlationId, ownerId, startedAtMs)
            is LaunchStatus.Refused -> ServiceLaunchReceipt.Refused(status.reason)
        }
    }
}
