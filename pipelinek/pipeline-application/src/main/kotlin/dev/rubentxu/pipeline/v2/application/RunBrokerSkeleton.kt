package dev.rubentxu.pipeline.v2.application

import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The transport cycle every broker of a run shares: one thread accepts, a small pool answers,
 * and closing stops both without waiting forever.
 *
 * ## What the skeleton owns, and what it does not decide
 *
 * The skeleton owns the transport it was given, the session token check, the accept loop, the
 * reading of one request line per connection and the closing of the transport and the threads.
 * It does not decide what a request means: [answerFor] is each broker's own judgement, and the
 * two refusal lines a connection can be owed — one for a line too big to read, one for a failure
 * while answering — are each broker's own words, because each broker speaks its own wire.
 *
 * Membership of the pool is decided here and nowhere else: a connection the pool refuses is
 * closed at once instead of being left hanging, and a connection that fails while it is answered
 * is told the broker failed — with no message of the failure, which may have been made of a
 * secret — and the worker goes on to the next connection.
 *
 * @param transport where the connections of the run arrive; the skeleton closes it.
 * @param sessionToken the token only this run holds; [isSessionToken] judges against it.
 * @param workerThreadPrefix the name prefix of the answering threads.
 * @param acceptorThreadName the name of the thread that accepts.
 * @param readDeadlineMillis how long a client has to send its request line.
 * @param joinMillis how long a close waits for one step to end before naming it still running.
 */
internal abstract class RunBrokerSkeleton(
    private val transport: ServiceTransport,
    private val sessionToken: String,
    workerThreadPrefix: String,
    acceptorThreadName: String,
    private val readDeadlineMillis: Long,
    private val joinMillis: Long = JOIN_MILLIS,
) : AutoCloseable {

    /** How big a request line this broker reads; above it the line is refused unreadable. */
    protected abstract val maxRequestLineBytes: Int

    /**
     * The answer line for [line], whatever [line] is. Each broker judges it in its own order and
     * never throws: an unreadable line and a failure inside the broker are both answered, each
     * with the word that says so.
     */
    internal abstract fun answerFor(line: String): String

    /** The line owed to a request line too big to read. */
    protected abstract fun unreadableLine(): String

    /** The line owed when answering a connection fails: a fixed word, never the failure. */
    protected abstract fun failureLine(): String

    private val closed = AtomicBoolean(false)

    private val workers = ThreadPoolExecutor(
        WORKERS,
        WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(WAITING_CONNECTIONS),
        daemonThreads(workerThreadPrefix),
        ThreadPoolExecutor.AbortPolicy(),
    )

    private val acceptor = Thread(::acceptLoop, acceptorThreadName).apply { isDaemon = true }

    /** Starts accepting. Returns nothing: each broker's `start` hands back its own type. */
    protected fun startAccepting() {
        acceptor.start()
    }

    /**
     * Whether [presented] is the token of this run.
     *
     * The comparison does not stop at the first different byte: how long it takes must not tell a
     * process how much of the token it guessed.
     */
    protected fun isSessionToken(presented: String): Boolean =
        MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            sessionToken.toByteArray(Charsets.UTF_8),
        )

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
            when (val read = connection.readLine(maxRequestLineBytes, readDeadlineMillis)) {
                is ServiceRead.Line -> connection.writeLine(answerFor(read.text))
                ServiceRead.TooLarge -> connection.writeLine(unreadableLine())
                ServiceRead.Closed, ServiceRead.TimedOut -> Unit
            }
        } catch (_: Throwable) {
            // The failure is the connection's, and what failed may have been made
            // of a secret: a best-effort word is all that is said, and the
            // worker goes on to the next connection.
            try {
                connection.writeLine(failureLine())
            } catch (_: Throwable) {
                // The peer is gone; there is nobody to tell.
            }
        } finally {
            closeQuietly(connection)
        }
    }

    private fun closeQuietly(connection: ServiceConnection) {
        try {
            connection.close()
        } catch (_: Exception) {
            // A connection that is already closed is a connection that is closed.
        }
    }

    /**
     * Stops answering and releases the transport. Idempotent.
     *
     * Every step is attempted once, whatever the steps before it did: a transport that fails
     * to close does not spare the threads, and threads that do not end inside the join do not
     * hide behind a transport that closed. What failed is told apart by step in a
     * [BrokerCloseException] naming the resources that are still running, so a caller closing
     * through a lease diagnoses the broker step instead of believing the broker stopped. An
     * interruption of the closing thread is recorded as its own failure and the interrupt is
     * restored before the exception travels.
     *
     * @throws BrokerCloseException when the transport could not be closed or a thread did not
     *   end inside the join.
     */
    open override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val failures = mutableListOf<BrokerCloseFailure>()
        var interrupted = false
        try {
            transport.close()
        } catch (failure: Exception) {
            if (failure is InterruptedException) interrupted = true
            failures += BrokerCloseFailure(STEP_TRANSPORT, failure)
        }
        workers.shutdownNow()
        acceptor.interrupt()
        var acceptorStillRunning = false
        var workersStillRunning = false
        if (Thread.currentThread() !== acceptor) {
            when (
                val outcome = brokerJoinOutcome { acceptor.join(joinMillis); !acceptor.isAlive }
            ) {
                BrokerJoinOutcome.Ended -> Unit
                BrokerJoinOutcome.Expired ->
                    failures += BrokerCloseFailure(STEP_ACCEPTOR, TimeoutException(ACCEPTOR_TIMEOUT_MESSAGE))
                is BrokerJoinOutcome.Interrupted -> {
                    interrupted = true
                    failures += BrokerCloseFailure(STEP_ACCEPTOR, outcome.cause)
                }
            }
            acceptorStillRunning = acceptor.isAlive
            when (
                val outcome = brokerJoinOutcome {
                    workers.awaitTermination(joinMillis, TimeUnit.MILLISECONDS)
                }
            ) {
                BrokerJoinOutcome.Ended -> Unit
                BrokerJoinOutcome.Expired -> {
                    workersStillRunning = true
                    failures += BrokerCloseFailure(STEP_WORKERS, TimeoutException(WORKERS_TIMEOUT_MESSAGE))
                }
                is BrokerJoinOutcome.Interrupted -> {
                    interrupted = true
                    workersStillRunning = !workers.isTerminated
                    failures += BrokerCloseFailure(STEP_WORKERS, outcome.cause)
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (failures.isNotEmpty()) {
            throw BrokerCloseException(failures, acceptorStillRunning, workersStillRunning)
        }
    }

    internal companion object {

        /** How long a client has to send its request line, in milliseconds. */
        const val DEFAULT_READ_DEADLINE_MILLIS: Long = 5_000L

        /** The closing step that releases the transport of a broker. */
        const val STEP_TRANSPORT: String = "transport"

        /** The closing step that ends the acceptor thread of a broker. */
        const val STEP_ACCEPTOR: String = "acceptor"

        /** The closing step that ends the worker pool of a broker. */
        const val STEP_WORKERS: String = "workers"

        private const val ACCEPTOR_TIMEOUT_MESSAGE: String = "the acceptor thread did not end inside the join"

        private const val WORKERS_TIMEOUT_MESSAGE: String = "the worker pool did not end inside the join"

        /** How many connections are answered at once. */
        private const val WORKERS: Int = 4

        /** How many connections may wait for a worker before the next one is refused. */
        private const val WAITING_CONNECTIONS: Int = 8

        /**
         * How long a close waits for one step to end, in milliseconds: the protective
         * maximum a closing names a step still running after, in production.
         */
        const val JOIN_MILLIS: Long = 2_000L

        private fun daemonThreads(prefix: String): ThreadFactory {
            val counter = AtomicInteger(0)
            return ThreadFactory { task ->
                Thread(task, "$prefix-${counter.incrementAndGet()}").apply { isDaemon = true }
            }
        }
    }
}

/**
 * What a wait for one closing step came to: the step ended, the wait ran out, or the
 * waiting thread was interrupted while it waited.
 */
internal sealed interface BrokerJoinOutcome {

    /** The step ended inside the wait. */
    data object Ended : BrokerJoinOutcome

    /** The wait ran out while the step was still going. */
    data object Expired : BrokerJoinOutcome

    /** The waiting thread was interrupted; [cause] is that interruption. */
    data class Interrupted(val cause: InterruptedException) : BrokerJoinOutcome
}

/**
 * Decides what a closing wait came to, from what the blocking call reports.
 *
 * The decision is told apart from the call itself so a caller can drive every outcome with a
 * wait it controls instead of paying the real timeout: [await] blocks as the real join or
 * termination wait does and reports whether the step ended, and an interruption of the
 * waiting thread travels as [BrokerJoinOutcome.Interrupted].
 */
internal fun brokerJoinOutcome(await: () -> Boolean): BrokerJoinOutcome =
    try {
        if (await()) BrokerJoinOutcome.Ended else BrokerJoinOutcome.Expired
    } catch (failure: InterruptedException) {
        BrokerJoinOutcome.Interrupted(failure)
    }

/**
 * One step of the closing of a broker that failed: its phase and its cause, in one incidence.
 *
 * [kind] is the label a diagnosis may repeat — the simple name of the cause's class. The cause
 * itself never travels into a diagnosis by step: its message may name a path or carry what a
 * diagnosis must not repeat, so only its kind is told apart there, while a catcher still
 * receives the failure itself as cause or suppressed.
 *
 * @property step the closing step that failed, by its fixed name.
 * @property cause the failure the step threw.
 */
internal data class BrokerCloseFailure(
    val step: String,
    val cause: Throwable,
) {

    /** The simple name of the cause's class: the only part of it a diagnosis repeats. */
    val kind: String get() = cause.javaClass.simpleName
}

/**
 * The closing of a broker reached every step and some of them failed.
 *
 * [failures] tells the steps apart in the order the closing attempted them. The first
 * failure's cause is the cause a catcher sees first; the rest travel as suppressed, so a step
 * that failed late does not mask the one that failed early. [acceptorStillRunning] and
 * [workersStillRunning] say which resources the closing left behind. The message is fixed: it
 * says the closing did not land cleanly and nothing read from the machine.
 */
internal class BrokerCloseException(
    val failures: List<BrokerCloseFailure>,
    val acceptorStillRunning: Boolean,
    val workersStillRunning: Boolean,
) : RuntimeException("the broker could not be closed cleanly", failures.first().cause) {

    init {
        require(failures.isNotEmpty()) { "a failed closing names at least one step" }
        failures.drop(1).forEach { addSuppressed(it.cause) }
    }
}
