package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionResult
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.events.RunStarted
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.SqliteEventStore
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.PipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.inspect.OperationInspectionResult
import dev.rubentxu.pipeline.v2.runtime.inspect.RunStructureResult
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeIntrospectionPort
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeIntrospectionResult
import dev.rubentxu.pipeline.v2.runtime.inspect.StructureRunOptions
import dev.rubentxu.pipeline.v2.service.ServiceSubscriptionRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The closing of the composed service.
 *
 * ## The guarantee under trial
 *
 * That closing the service gives EVERY piece back exactly once, in the
 * order that protects the store: the server first, the supervised
 * children next, the store only when no child thread lives any more, and
 * the telemetry last and once. A piece that fails cannot skip the pieces
 * behind it, and two closings asked for at the same time —the shutdown
 * hook and the end of the verb— cannot walk the pieces in parallel.
 *
 * ## The capacity this serves
 *
 * The operator stops the service and the process ends. What is at stake
 * is what happens in between: a child that outlived the shutdown budget
 * may still write the terminal of its run in the store, and a store
 * closed under it turns that write into a failure nobody reads; a server
 * whose transport is already broken must not leave the children
 * unsupervised or the telemetry unexported.
 *
 * ## Why the transport fails here
 *
 * The failing piece has to be a real one: the server is the real server,
 * the supervisor is the real one and the store is a real SQLite store in
 * a temporary directory. Only the transport is a double, and it fails the
 * way a broken socket fails —by throwing from [ServiceTransport.close].
 * The child is a fake at the port, as in the supervisor's own rows,
 * because what is under trial is the closing and not the child.
 */
class ServeCompositionCloseTest {

    /**
     * Two closings at once, a broken server and a child that will not end.
     *
     * The server close throws, and still: the children are stopped (and
     * kept, because the blocked one has not ended), the store is NOT
     * closed under the living child —a fact can still be appended to it—
     * and the telemetry is closed exactly once. Once the child ends, a
     * closing asked again closes the store, and the telemetry count does
     * not move.
     */
    @Test
    fun `two closings at once release every piece once even when the server fails and a child outlives the stop`(
        @TempDir root: Path,
    ) {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val port = FakePort { request, sink ->
            sink.append(receiptOf(request))
            started.countDown()
            var released = false
            while (!released) {
                try {
                    release.await()
                    released = true
                } catch (_: InterruptedException) {
                    // A child that ignores the interruption outlives the budget.
                }
            }
        }
        val supervisor = supervisor(root, port)
        val transport = FailingTransport()
        val server = ServiceServer(
            transport,
            operations(),
            streets(),
            authorizations(),
        )
        val store = SqliteEventStore(root.resolve("events.db").toString())
        val telemetryFailure = IllegalStateException("the exporter is already gone")
        val telemetry = CountingTelemetry(telemetryFailure)
        val composed = ServeComposition.Composed(
            server = server,
            supervisor = supervisor,
            store = store,
            storePurpose = EventStorePurpose.Write,
            authorizationCount = 1,
            credentials = null,
            telemetry = telemetry,
        )
        try {
            assertInstanceOf(
                ServiceStartOutcome.Accepted::class.java,
                supervisor.start(request()),
                "the child owns itself before it blocks",
            )
            assertTrue(started.await(5, TimeUnit.SECONDS), "the child reached its block")
            store.append(RunStarted("evt-1", "run-close", 0L, Instant.EPOCH, "build.kts"))

            val firstReturned = AtomicBoolean(false)
            val secondReturned = AtomicBoolean(false)
            val told = AtomicReference<ServeCompositionCloseException?>()
            val toldCount = AtomicInteger(0)
            fun closing(returned: AtomicBoolean): Thread = thread {
                try {
                    composed.close()
                } catch (failure: ServeCompositionCloseException) {
                    told.set(failure)
                    toldCount.incrementAndGet()
                } finally {
                    returned.set(true)
                }
            }
            val first = closing(firstReturned)
            val second = closing(secondReturned)
            first.join(10_000L)
            second.join(10_000L)

            assertTrue(firstReturned.get(), "the first closing returned")
            assertTrue(secondReturned.get(), "the second closing returned")
            assertEquals(1, toldCount.get(), "the diagnosis was told once")
            assertEquals(listOf("server", "telemetry"), told.get()?.failures?.map { it.step })
            assertSame(telemetryFailure, told.get()?.suppressed?.singleOrNull())
            assertInstanceOf(ServiceServerCloseException::class.java, told.get()?.cause)
            assertEquals(
                1,
                transport.closeAttempts.get(),
                "the broken server was attempted once, not once per closing",
            )
            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "the children were stopped even though the server failed, and the blocked one is kept",
            )
            assertEquals(
                1,
                telemetry.closes.get(),
                "the telemetry was exported exactly once",
            )
            store.append(RunStarted("evt-2", "run-close", 0L, Instant.EPOCH, "build.kts"))
            store.flush()
            assertEquals(
                listOf("evt-1", "evt-2"),
                store.eventsFor("run-close").map { it.eventId }.toList(),
                "the store still takes facts while the child lives: it was not closed under it",
            )
        } finally {
            release.countDown()
        }

        composed.close()

        assertFalse(
            supervisor.hasLiveSupervisedChildren(),
            "once released, the child ended",
        )
        assertEquals(
            1,
            telemetry.closes.get(),
            "the retry did not export the telemetry a second time",
        )
        store.append(RunStarted("evt-3", "run-close", 0L, Instant.EPOCH, "build.kts"))
        assertEquals(
            listOf("evt-1", "evt-2"),
            store.eventsFor("run-close").map { it.eventId }.toList(),
            "the store was closed once no child lived: a later fact no longer lands",
        )
    }

    /**
     * The last child is released after the closing deadline already ran.
     *
     * The closing is asked once and its budget expires with the child still
     * alive, so the store stays open. When the child finally ends, the
     * store is released by that ending itself —exactly once— with no
     * further closing asked: a fact appended afterwards no longer lands.
     */
    @Test
    fun `releasing the last child after the deadline closes the store without another closing`(
        @TempDir root: Path,
    ) {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val port = FakePort { request, sink ->
            sink.append(receiptOf(request))
            started.countDown()
            var released = false
            while (!released) {
                try {
                    release.await()
                    released = true
                } catch (_: InterruptedException) {
                    // A child that ignores the interruption outlives the budget.
                }
            }
        }
        val supervisor = supervisor(root, port)
        val server = ServiceServer(
            FailingTransport(),
            operations(),
            streets(),
            authorizations(),
        )
        val store = SqliteEventStore(root.resolve("events.db").toString())
        val telemetry = CountingTelemetry()
        val composed = ServeComposition.Composed(
            server = server,
            supervisor = supervisor,
            store = store,
            storePurpose = EventStorePurpose.Write,
            authorizationCount = 1,
            credentials = null,
            telemetry = telemetry,
        )
        try {
            assertInstanceOf(
                ServiceStartOutcome.Accepted::class.java,
                supervisor.start(request()),
                "the child owns itself before it blocks",
            )
            assertTrue(started.await(5, TimeUnit.SECONDS), "the child reached its block")
            store.append(RunStarted("evt-1", "run-close", 0L, Instant.EPOCH, "build.kts"))

            val told = assertThrows(ServeCompositionCloseException::class.java) { composed.close() }
            assertEquals(listOf("server"), told.failures.map { it.step })
            assertInstanceOf(ServiceServerCloseException::class.java, told.cause)

            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "the child outlived the closing budget and is kept",
            )
            store.append(RunStarted("evt-2", "run-close", 0L, Instant.EPOCH, "build.kts"))
            store.flush()
            assertEquals(
                listOf("evt-1", "evt-2"),
                store.eventsFor("run-close").map { it.eventId }.toList(),
                "the store stayed open while the child lived: the closing did not release it under the child",
            )
            assertEquals(1, telemetry.closes.get(), "the telemetry was exported exactly once")

            release.countDown()

            assertTrue(
                awaitStoreClosed(store),
                "the last child drained and released the store without another closing",
            )
            assertFalse(
                supervisor.hasLiveSupervisedChildren(),
                "no child thread lives any more",
            )
        } finally {
            release.countDown()
            composed.close()
        }
    }

    /**
     * Waits until a fact appended to [store] no longer lands there: the
     * store was released. Each probe is given a bounded chance to land —
     * an open store takes a fact in well under it, a closed one never
     * does, and flushing a closed store would wait out its own barrier
     * instead of answering.
     */
    private fun awaitStoreClosed(store: SqliteEventStore): Boolean {
        val deadline = System.nanoTime() + 5_000_000_000L
        var attempt = 0
        while (System.nanoTime() < deadline) {
            attempt++
            val probe = "evt-probe-$attempt"
            store.append(RunStarted(probe, "run-close", 0L, Instant.EPOCH, "build.kts"))
            var landed = false
            val chanceEnds = System.nanoTime() + 200_000_000L
            while (!landed && System.nanoTime() < chanceEnds) {
                landed = store.eventsFor("run-close").any { it.eventId == probe }
                if (!landed) Thread.sleep(5L)
            }
            if (!landed) return true
        }
        return false
    }

    /** The request that starts the one blocked child of these rows. */
    private fun request(): ServiceStartRequest = ServiceStartRequest(
        script = "build.kts",
        workspace = null,
        idempotencyKey = null,
        credentialDigest = "digest-of-the-client",
    )

    /**
     * The supervisor of [root] over [port], with a shutdown budget short
     * enough that a blocked child outlives it inside the row.
     */
    private fun supervisor(root: Path, port: DurableTaskRuntime): ServiceRunSupervisor {
        val scripts = Files.createDirectories(root.resolve("scripts"))
        Files.writeString(scripts.resolve("build.kts"), "print(1)")
        val reading = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))
        val registry = assertInstanceOf(ServiceStartRegistryReading.Read::class.java, reading).registry
        return ServiceRunSupervisor(
            admission = ServiceStartAdmission(scripts, null),
            runPolicy = ServiceRunPolicy(
                eventStore = root.resolve("events.db").toString(),
                controlRoot = root.resolve("control").toString(),
                deadlineMillis = 60_000L,
                allowNetwork = false,
            ),
            command = ServiceRunCommand(
                javaBinary = "/usr/bin/java",
                classpath = "/tmp/classpath",
                mainClass = "dev.rubentxu.pipeline.v2.application.MainKt",
            ),
            port = port,
            registry = registry,
            limits = ServiceStartLimits(),
            supervisionRoot = root.resolve("supervisions"),
            closer = RecordingCloser(),
            shutdownWaitMillis = 400L,
        )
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

    /** The receipt the child of [request] printed when it took ownership. */
    private fun receiptOf(request: TaskExecutionRequest): OutputChunk {
        val argv = (request.task as TaskSpec.ExecTask).argv
        val index = argv.indexOf("--correlation-id")
        val correlation = argv[index + 1]
        return OutputChunk.stdout(
            (
                """{"schema":"pipelinek.launch/1","runId":"run-close","correlationId":"$correlation",""" +
                    """"ownerId":"owner-1","startedAtMs":1700,"status":"Launched"}""" + "\n"
                ).toByteArray(),
        )
    }

    /**
     * A closer that keeps what it was asked to write, so the row does not
     * need a second store lane to observe the supervisor.
     */
    private class RecordingCloser : SupervisedRunCloser {
        private val ends = ConcurrentHashMap<String, SupervisedRunEnd>()

        override fun closeWithoutTerminal(runId: String, end: SupervisedRunEnd): SupervisedRunClosure {
            ends[runId] = end
            return SupervisedRunClosure.Closed("event-of-the-lane")
        }
    }

    /** A port that launches a child that behaves the way the test says. */
    private class FakePort(
        private val behaviour: suspend (TaskExecutionRequest, ExecutionOutputSink) -> Unit,
    ) : DurableTaskRuntime {
        override suspend fun execute(
            request: TaskExecutionRequest,
            outputSink: ExecutionOutputSink,
        ): TaskExecutionResult {
            behaviour(request, outputSink)
            return TaskExecutionResult(exitCode = 0, startedAtEpochMs = 0L, endedAtEpochMs = 0L)
        }
    }

    /** A transport with nothing to accept and a close that always fails. */
    private class FailingTransport : ServiceTransport {
        val closeAttempts = AtomicInteger(0)

        override fun accept(): ServiceConnection? = null

        override fun close() {
            closeAttempts.incrementAndGet()
            throw IllegalStateException("the transport is already gone")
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

    /** The telemetry that produces nothing and counts its closings, failing when told. */
    private class CountingTelemetry(
        private val failure: RuntimeException? = null,
    ) : PipelineTelemetry by NoopPipelineTelemetry {
        val closes = AtomicInteger(0)

        override fun close() {
            closes.incrementAndGet()
            failure?.let { throw it }
        }
    }
}
