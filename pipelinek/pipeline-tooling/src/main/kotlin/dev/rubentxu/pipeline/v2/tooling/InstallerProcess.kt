package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// One bounded run of the installer binary. The process is fed from an empty
// pipe that is closed at once, so a prompt it raises meets end-of-file
// instead of a terminal nobody answers; its two output streams are drained
// into buffers that stop at the catalogue quota; and the wait polls the
// deadline, the output quota and the cancellation probe together, so no
// outcome needs the process to cooperate in order to stop it.

internal sealed interface InstallerRun {
    data class Completed(val exitCode: Int, val stdout: String, val stderr: String) : InstallerRun
    data object TimedOut : InstallerRun
    data object Cancelled : InstallerRun
    data object OutputExceeded : InstallerRun
    data class StartFailed(val detail: String) : InstallerRun
}

internal object InstallerProcesses {

    private const val POLL_MILLIS: Long = 25L
    private const val JOIN_MILLIS: Long = 2_000L

    /**
     * Runs [command] in [workingDirectory] with exactly [environment], under [limits].
     *
     * The environment is the caller's map and nothing else: the builder
     * starts from it rather than inheriting the parent process, so a
     * variable nobody placed there cannot reach the installer. [cancelled]
     * is probed while the process runs; a true answer stops it the same way
     * the deadline does, with its own named outcome.
     */
    fun run(
        command: List<String>,
        workingDirectory: java.nio.file.Path,
        environment: Map<String, String>,
        limits: ToolInstallLimits,
        cancelled: () -> Boolean,
    ): InstallerRun {
        val capture = BoundedCapture(limits.maxOutputBytes)
        val process = try {
            val builder = ProcessBuilder(command)
            builder.directory(workingDirectory.toFile())
            builder.environment().clear()
            builder.environment().putAll(environment)
            builder.redirectInput(ProcessBuilder.Redirect.PIPE)
            builder.start()
        } catch (error: IOException) {
            return InstallerRun.StartFailed(error.message ?: "installer '${command.firstOrNull()}' could not be started")
        } catch (error: RuntimeException) {
            return InstallerRun.StartFailed(error.message ?: "installer '${command.firstOrNull()}' could not be started")
        }
        capture.attach(process)
        try {
            process.outputStream.close()
        } catch (error: IOException) {
            // The pipe is already gone; the run reports its own outcome.
        }
        val stdoutThread = drainThread(process.inputStream, capture.stdout)
        val stderrThread = drainThread(process.errorStream, capture.stderr)
        stdoutThread.start()
        stderrThread.start()
        val outcome = awaitOutcome(process, capture, limits, cancelled)
        if (outcome !is InstallerRun.Completed) {
            process.destroyForcibly()
        }
        joinQuietly(stdoutThread)
        joinQuietly(stderrThread)
        return when (outcome) {
            is InstallerRun.Completed -> InstallerRun.Completed(
                exitCode = process.exitValue(),
                stdout = capture.stdoutText(),
                stderr = capture.stderrText(),
            )
            else -> outcome
        }
    }

    private fun awaitOutcome(
        process: Process,
        capture: BoundedCapture,
        limits: ToolInstallLimits,
        cancelled: () -> Boolean,
    ): InstallerRun {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(limits.timeoutSeconds)
        while (process.isAlive) {
            val finished = try {
                process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                return InstallerRun.Cancelled
            }
            if (finished) break
            if (capture.exceeded.get()) return InstallerRun.OutputExceeded
            if (cancelled()) return InstallerRun.Cancelled
            if (System.nanoTime() - deadlineNanos >= 0) return InstallerRun.TimedOut
        }
        if (capture.exceeded.get()) return InstallerRun.OutputExceeded
        return InstallerRun.Completed(process.exitValue(), capture.stdoutText(), capture.stderrText())
    }

    private fun drainThread(stream: java.io.InputStream, sink: (ByteArray, Int) -> Unit): Thread =
        Thread {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            try {
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    sink(buffer, read)
                }
            } catch (error: IOException) {
                // A destroyed process closes its streams; the run already has its outcome.
            }
        }.apply { isDaemon = true }

    private fun joinQuietly(thread: Thread) {
        try {
            thread.join(JOIN_MILLIS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private class BoundedCapture(private val capBytes: Long) {
        val exceeded = AtomicBoolean(false)
        private val total = AtomicLong(0)
        private val stdoutBuffer = ByteArrayOutputStream()
        private val stderrBuffer = ByteArrayOutputStream()
        @Volatile private var process: Process? = null

        val stdout: (ByteArray, Int) -> Unit = { bytes, count -> offer(stdoutBuffer, bytes, count) }
        val stderr: (ByteArray, Int) -> Unit = { bytes, count -> offer(stderrBuffer, bytes, count) }

        fun attach(owner: Process) {
            process = owner
        }

        fun stdoutText(): String = synchronized(stdoutBuffer) { stdoutBuffer.toString(Charsets.UTF_8) }

        fun stderrText(): String = synchronized(stderrBuffer) { stderrBuffer.toString(Charsets.UTF_8) }

        private fun offer(sink: ByteArrayOutputStream, bytes: ByteArray, count: Int) {
            val combined = total.addAndGet(count.toLong())
            if (combined > capBytes) {
                exceeded.set(true)
                process?.destroyForcibly()
                return
            }
            synchronized(sink) {
                sink.write(bytes, 0, count)
            }
        }
    }
}
