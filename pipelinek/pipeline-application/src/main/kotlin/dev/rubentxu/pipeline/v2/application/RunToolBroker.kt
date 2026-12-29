package dev.rubentxu.pipeline.v2.application

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The tool broker of ONE run: it answers the tool requests of that run and of no other.
 *
 * ## What it decides, and in which order
 *
 * A request is judged in this order, and the order is the contract, because each step reveals
 * less than the one after it:
 *
 * 1. **The session.** The token of the request must be the token of this run. A process that
 *    does not hold it learns nothing else.
 * 2. **The port.** Only now is the provider of this run asked, and only for the requirement
 *    the request carries. The broker holds no installation and reads no descriptor from disk:
 *    where releases live is the provider's contract, not the broker's.
 *
 * ## Threads
 *
 * One thread accepts, and a small pool answers. A request answers on a connection of its own
 * and the connection closes after the answer, so a client that is slow occupies a worker for
 * at most the read deadline — an acquisition itself waits for the provider, bounded by the
 * provider's own deadline, which is shorter than the time the run waits for an answer.
 *
 * @param transport where the connections of the run arrive; the broker closes it.
 * @param sessionToken the token only this run holds.
 * @param port the provider of this run; the broker does NOT close it: the lease that owns the
 *   port closes it when the run is over.
 * @param readDeadlineMillis how long a client has to send its request line.
 */
// Open so a test can fail the close of this broker without opening a socket.
internal open class RunToolBroker(
    private val transport: ServiceTransport,
    private val sessionToken: String,
    private val port: ToolBrokerPort,
    private val readDeadlineMillis: Long = DEFAULT_READ_DEADLINE_MILLIS,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    private val workers = ThreadPoolExecutor(
        WORKERS,
        WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(WAITING_CONNECTIONS),
        daemonThreads("pipelinek-tool-broker-worker"),
        ThreadPoolExecutor.AbortPolicy(),
    )

    private val acceptor = Thread(::acceptLoop, "pipelinek-tool-broker-accept").apply {
        isDaemon = true
    }

    /** Starts answering. Returns this broker so that the caller can hold it in one expression. */
    fun start(): RunToolBroker {
        acceptor.start()
        return this
    }

    /**
     * The answer line for [line], whatever [line] is.
     *
     * It never throws: a request the broker cannot judge is answered with the word that says
     * so, and a failure inside the broker is answered with the word that says THAT.
     */
    internal fun answerFor(line: String): String =
        when (val reading = ToolBrokerWire.decodeRequest(line)) {
            ToolBrokerWire.RequestReading.Unreadable -> refusedWord(ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE)
            is ToolBrokerWire.RequestReading.Read -> judge(reading.request)
        }

    private fun judge(request: ToolBrokerWire.Request): String {
        val presented = when (request) {
            is ToolBrokerWire.Request.Acquire -> request.token
            is ToolBrokerWire.Request.Release -> request.token
        }
        if (!sameSession(presented)) return refusedWord(ToolBrokerWire.REFUSAL_SESSION_NOT_RECOGNIZED)
        return try {
            when (request) {
                is ToolBrokerWire.Request.Acquire -> acquire(request)
                is ToolBrokerWire.Request.Release -> ToolBrokerWire.encodeReleased(port.release(request.idempotencyKey))
            }
        } catch (_: Exception) {
            refusedWord(ToolBrokerWire.REFUSAL_BROKER_FAILED)
        }
    }

    private fun acquire(request: ToolBrokerWire.Request.Acquire): String =
        when (val resolution = port.acquire(request.requirement, request.idempotencyKey, request.acquisitionOrdinal)) {
            is ToolResolution.Granted -> ToolBrokerWire.encodeGranted(resolution.revision, resolution.materialization)
            is ToolResolution.Refused -> ToolBrokerWire.encodeRefused(resolution.refusal)
        }

    /**
     * Whether [presented] is the token of this run.
     *
     * The comparison does not stop at the first different byte: how long it takes must not tell
     * a process how much of the token it guessed.
     */
    private fun sameSession(presented: String): Boolean =
        MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            sessionToken.toByteArray(Charsets.UTF_8),
        )

    private fun refusedWord(word: String): String = buildJsonObject {
        put("schema", ToolBrokerWire.SCHEMA)
        put("ok", false)
        put("refusal", word)
    }.toString()

    private fun acceptLoop() {
        while (!closed.get()) {
            val connection = try {
                transport.accept()
            } catch (_: Exception) {
                // The transport is closed, or it cannot accept any more. A broker
                // that cannot accept is a broker the run finds unreachable, which
                // is a named refusal and not a fallback to another source.
                null
            } ?: return
            try {
                workers.execute { serve(connection) }
            } catch (_: RejectedExecutionException) {
                closeQuietly(connection)
            }
        }
    }

    /** Reads the request of one connection, answers it, and closes the connection. */
    private fun serve(connection: ServiceConnection) {
        try {
            when (val read = connection.readLine(ToolBrokerWire.MAX_REQUEST_LINE_BYTES, readDeadlineMillis)) {
                is ServiceRead.Line -> connection.writeLine(answerFor(read.text))
                ServiceRead.TooLarge -> connection.writeLine(refusedWord(ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE))
                ServiceRead.Closed, ServiceRead.TimedOut -> Unit
            }
        } catch (_: Throwable) {
            tryToRefuse(connection)
        } finally {
            closeQuietly(connection)
        }
    }

    private fun tryToRefuse(connection: ServiceConnection) {
        try {
            connection.writeLine(refusedWord(ToolBrokerWire.REFUSAL_BROKER_FAILED))
        } catch (_: Throwable) {
            // The peer is gone; there is nobody to tell.
        }
    }

    private fun closeQuietly(connection: ServiceConnection) {
        try {
            connection.close()
        } catch (_: Exception) {
            // A connection that is already closed is a connection that is closed.
        }
    }

    /** Stops answering and releases the transport. Idempotent. */
    open override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            transport.close()
        } catch (_: Exception) {
            // The transport is going away either way.
        }
        workers.shutdownNow()
        acceptor.interrupt()
        if (Thread.currentThread() !== acceptor) {
            acceptor.join(JOIN_MILLIS)
            workers.awaitTermination(JOIN_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    private fun daemonThreads(prefix: String): ThreadFactory {
        val counter = AtomicInteger(0)
        return ThreadFactory { task ->
            Thread(task, "$prefix-${counter.incrementAndGet()}").apply { isDaemon = true }
        }
    }

    internal companion object {

        /** How long a client has to send its request line, in milliseconds. */
        const val DEFAULT_READ_DEADLINE_MILLIS: Long = 5_000L

        /** How many connections are answered at once. */
        private const val WORKERS: Int = 4

        /** How many connections may wait for a worker before the next one is refused. */
        private const val WAITING_CONNECTIONS: Int = 8

        /** How long a close waits for the threads to end, in milliseconds. */
        private const val JOIN_MILLIS: Long = 2_000L
    }
}
