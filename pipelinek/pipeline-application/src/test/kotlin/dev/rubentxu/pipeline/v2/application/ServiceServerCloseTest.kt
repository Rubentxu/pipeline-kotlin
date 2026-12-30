package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.inspect.OperationInspectionResult
import dev.rubentxu.pipeline.v2.runtime.inspect.RunStructureResult
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeIntrospectionPort
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeIntrospectionResult
import dev.rubentxu.pipeline.v2.runtime.inspect.StructureRunOptions
import dev.rubentxu.pipeline.v2.service.ServiceSubscriptionRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The closing of the server, over the pieces it owns.
 *
 * ## The guarantee under trial
 *
 * That a broken transport cannot spare the workers: the transport is closed, the workers of
 * the questions are stopped and the workers of the changes are stopped, in that order and
 * each exactly once, whatever an earlier step did. What failed is told apart by step and by
 * kind and never by message, the first failure is the cause and the rest travel suppressed,
 * and asking twice —at once or in turns— walks the steps once.
 *
 * ## Why the pieces are doubled here
 *
 * A failure has to be injected into each step and a stopping has to be observed where it
 * lands, so the rows close the real [closeServiceServer] over counting doubles of the
 * transport and of both pools, and over real pools when what is at stake is that no work
 * is left behind. The server rows keep the real server and double only its transport,
 * because what they ask is that the server asks the closing once.
 */
class ServiceServerCloseTest {

    /**
     * The transport fails, and both pools are still stopped, each exactly once.
     *
     * The failure is told apart as the transport step, by its kind, with the transport's
     * own failure as the cause a catcher sees first and nothing suppressed behind it.
     */
    @Test
    fun `a transport that fails does not spare either pool and each is stopped exactly once`() {
        val transportFailure = IllegalStateException("the transport is already gone")
        val transport = CountingTransport(transportFailure)
        val workers = CountingExecutor()
        val mutatingWorkers = CountingExecutor()
        try {
            val failure = closeServiceServer(transport, workers, mutatingWorkers)

            assertEquals(1, transport.closeAttempts.get(), "the transport was attempted once")
            assertEquals(1, workers.shutdownNowAttempts.get(), "the workers of the questions were stopped once")
            assertEquals(
                1,
                mutatingWorkers.shutdownNowAttempts.get(),
                "the workers of the changes were stopped once",
            )
            assertEquals(
                listOf(ServiceServerCloseFailure("transport", transportFailure)),
                failure?.failures,
                "the failure is told apart by its step and its kind",
            )
            assertSame(transportFailure, failure?.cause, "the first failure is the cause")
            assertEquals(emptyList<Throwable>(), failure?.suppressed?.toList(), "nothing travels suppressed")
        } finally {
            workers.forceStop()
            mutatingWorkers.forceStop()
        }
    }

    /**
     * The transport and the first pool fail, and the second pool is still attempted.
     *
     * The diagnosis carries the step and the kind of each failure, in the order attempted,
     * and no message any failure carried: what a broken piece said —a path, a name— stays
     * out of it. The first failure is the cause and the second travels suppressed behind it.
     */
    @Test
    fun `a failing first pool does not spare the second and the diagnosis carries no message`() {
        val marker = "sensitive-marker"
        val transportFailure = IllegalStateException("transport $marker")
        val workersFailure = IllegalStateException("workers $marker")
        val transport = CountingTransport(transportFailure)
        val workers = CountingExecutor(failure = workersFailure)
        val mutatingWorkers = CountingExecutor()
        try {
            val failure = closeServiceServer(transport, workers, mutatingWorkers)

            assertEquals(1, transport.closeAttempts.get(), "the transport was attempted once")
            assertEquals(1, workers.shutdownNowAttempts.get(), "the workers of the questions were attempted once")
            assertEquals(
                1,
                mutatingWorkers.shutdownNowAttempts.get(),
                "the workers of the changes were attempted although the first pool failed",
            )
            assertEquals(
                listOf(
                    ServiceServerCloseFailure("transport", transportFailure),
                    ServiceServerCloseFailure("workers", workersFailure),
                ),
                failure?.failures,
                "each failure is told apart in the order the closing attempted it",
            )
            assertEquals(
                listOf("IllegalStateException", "IllegalStateException"),
                failure?.failures?.map { it.kind },
                "the diagnosis repeats only the kind of each failure",
            )
            assertFalse(
                failure?.message?.contains(marker) == true,
                "the diagnosis says nothing read from a failure's message",
            )
            assertSame(transportFailure, failure?.cause, "the earliest failure is the cause")
            assertEquals(
                listOf<Throwable>(workersFailure),
                failure?.suppressed?.toList(),
                "the later failure travels suppressed behind the first",
            )
        } finally {
            workers.forceStop()
            mutatingWorkers.forceStop()
        }
    }

    /**
     * A clean closing stops real pools with work in flight and leaves none behind.
     *
     * Both pools are stopped exactly once; the blocked work is interrupted and both pools
     * terminate, so nothing outlives the closing.
     */
    @Test
    fun `a clean closing stops the real pools and leaves no work behind`() {
        val transport = CountingTransport()
        val workers = CountingExecutor()
        val mutatingWorkers = CountingExecutor()
        val started = CountDownLatch(2)
        val interrupted = AtomicInteger(0)
        val never = CountDownLatch(1)
        fun blockedWork(): Runnable = Runnable {
            started.countDown()
            try {
                never.await()
            } catch (_: InterruptedException) {
                interrupted.incrementAndGet()
            }
        }
        try {
            workers.execute(blockedWork())
            mutatingWorkers.execute(blockedWork())
            assertTrue(started.await(5, TimeUnit.SECONDS), "both pools hold their work")

            val failure = closeServiceServer(transport, workers, mutatingWorkers)

            assertNull(failure, "a closing that lands cleanly tells no failure")
            assertEquals(1, transport.closeAttempts.get(), "the transport was closed once")
            assertEquals(1, workers.shutdownNowAttempts.get(), "the workers of the questions were stopped once")
            assertEquals(
                1,
                mutatingWorkers.shutdownNowAttempts.get(),
                "the workers of the changes were stopped once",
            )
            assertTrue(
                workers.awaitTermination(5, TimeUnit.SECONDS),
                "the workers of the questions ended",
            )
            assertTrue(
                mutatingWorkers.awaitTermination(5, TimeUnit.SECONDS),
                "the workers of the changes ended",
            )
            assertEquals(2, interrupted.get(), "the work in flight was interrupted, not abandoned")
        } finally {
            workers.forceStop()
            mutatingWorkers.forceStop()
        }
    }

    /**
     * Two closings at once walk the steps of the real server once, and a third does nothing.
     */
    @Test
    fun `two closings at once walk the server steps exactly once`() {
        val transport = CountingTransport()
        val server = ServiceServer(transport, operations(), streets(), authorizations())
        val gate = CountDownLatch(1)
        val returned = AtomicInteger(0)
        fun closing(): Thread = thread {
            gate.await()
            server.close()
            returned.incrementAndGet()
        }
        val first = closing()
        val second = closing()
        gate.countDown()
        first.join(10_000L)
        second.join(10_000L)

        assertEquals(2, returned.get(), "both closings returned")
        assertEquals(1, transport.closeAttempts.get(), "the transport was closed once, not once per closing")

        server.close()
        assertEquals(1, transport.closeAttempts.get(), "a closing asked again does nothing")
    }

    /**
     * A server whose transport fails tells the failure once; a second closing is a no-op.
     */
    @Test
    fun `a server whose transport fails tells the failure once and a second closing does nothing`() {
        val failure = IllegalStateException("the transport is already gone")
        val transport = CountingTransport(failure)
        val server = ServiceServer(transport, operations(), streets(), authorizations())

        val told = assertThrows(ServiceServerCloseException::class.java) { server.close() }

        assertEquals(
            listOf(ServiceServerCloseFailure("transport", failure)),
            told.failures,
            "the transport failure is told apart",
        )
        assertSame(failure, told.cause, "the transport failure is the cause")

        server.close()
        assertEquals(1, transport.closeAttempts.get(), "the steps were walked once")
    }

    /** The authorizations of a service with one operator token. */
    private fun authorizations(): ServiceAuthorizations =
        ServiceAuthorizations.of(listOf(ServiceAuthorization("token-1", "operator", ServiceScope.All)))

    /** The operations a closing never asks, over a port that is never asked. */
    private fun operations(): ServiceOperations = ServiceOperations(
        introspection = UnusedPort(),
        substrate = {
            ServiceSubstrate(
                eventStore = "/tmp/state/pipelinek.db",
                controlRoot = "/tmp/state/ctl",
                eventStorePresent = true,
                controlRootPresent = true,
            )
        },
        starts = ServiceTestStarter(),
        cancellations = null,
    )

    /** Streets that serve nothing: these rows never open a connection. */
    private fun streets(): ServiceStreets = object : ServiceStreets {
        override fun serve(connection: ServiceConnection, request: ServiceSubscriptionRequest) = Unit
    }

    /** A transport with nothing to accept, counting its closings and failing when told. */
    private class CountingTransport(
        private val failure: RuntimeException? = null,
    ) : ServiceTransport {
        val closeAttempts = AtomicInteger(0)

        override fun accept(): ServiceConnection? = null

        override fun close() {
            closeAttempts.incrementAndGet()
            failure?.let { throw it }
        }
    }

    /**
     * A pool that counts its shapings: every `shutdownNow` is recorded, and the backing
     * pool is stopped only when no failure was injected.
     */
    private class CountingExecutor(
        private val failure: RuntimeException? = null,
        private val delegate: ExecutorService = Executors.newFixedThreadPool(1) { runnable ->
            Thread(runnable, "pipelinek-service-close-test").apply { isDaemon = true }
        },
    ) : ExecutorService by delegate {
        val shutdownNowAttempts = AtomicInteger(0)

        override fun shutdownNow(): MutableList<Runnable> {
            shutdownNowAttempts.incrementAndGet()
            failure?.let { throw it }
            return delegate.shutdownNow()
        }

        /** Stops the backing pool when the row's injected failure kept it alive. */
        fun forceStop() {
            runCatching { delegate.shutdownNow() }
        }
    }

    /** A port that is never asked, because these rows are about the closing. */
    private class UnusedPort : RuntimeIntrospectionPort {
        override fun inspect(runId: String): RuntimeIntrospectionResult =
            throw UnsupportedOperationException("these rows do not ask about a run")

        override fun runStructure(
            runId: String,
            options: StructureRunOptions,
        ): RunStructureResult = throw UnsupportedOperationException("these rows do not ask about a run")

        override fun inspectOperation(
            operationId: String,
            attempt: Int,
        ): OperationInspectionResult = throw UnsupportedOperationException(
            "these rows do not ask about a run",
        )
    }
}
