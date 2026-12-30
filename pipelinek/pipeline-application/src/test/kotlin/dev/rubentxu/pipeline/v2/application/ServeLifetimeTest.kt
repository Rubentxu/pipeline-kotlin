package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionResult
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The lifetime of the composed service, from serving to the exit it ends with.
 *
 * ## The guarantee under trial
 *
 * That serving a composed service prints what it serves, serves until the
 * transport stops, and then gives every piece back exactly once —including
 * when the closing that belongs to a shutdown asked first, while the
 * serving was still in flight, and when a piece of that closing fails: the
 * pieces behind the failed one are still given back, and the failure is
 * told by step, once.
 *
 * ## The capacity this serves
 *
 * The operator stops the service and the process ends. What is at stake is
 * that the way out and the shutdown hook cannot both walk the pieces of the
 * composed service, and that a broken piece cannot leave the children, the
 * store or the telemetry behind it unclosed.
 *
 * ## Why the pieces are real here
 *
 * The server, the supervisor and the store are the real ones, over a
 * temporary directory: the closing walks real pieces, and only the
 * transport is a double —exhausted at once, blocked on a latch the row
 * controls, or failing its close the way a broken socket fails. No child
 * is started: what is under trial is the lifetime around the serving, not
 * the runs behind it.
 */
class ServeLifetimeTest {

    /**
     * The normal sequence: the service announces itself, serving ends when
     * the transport has no more connections, and the exit says the service
     * stopped, with every piece given back exactly once.
     */
    @Test
    fun `serving until the transport stops announces the service and closes it once`(
        @TempDir root: Path,
    ) {
        val transport = ImmediateTransport()
        val telemetry = CountingTelemetry()
        val fixture = fixture(root, transport, telemetry)
        val captured = ByteArrayOutputStream()
        val out = PrintStream(captured, true, "UTF-8")
        try {
            val exit = ServeLifetime.serveUntilStopped(
                fixture.composed,
                fixture.substrate,
                ServiceTrustProfile.TrustedLocal,
                fixture.authorizationPath,
                fixture.policy,
                out,
                ServeSessionModes.LocalStore,
            )

            assertEquals(CliExit.Success("the service stopped"), exit)
            val lines = captured.toString("UTF-8").lines().filter { it.isNotEmpty() }
            assertEquals(
                "pipelinek service listening on ${fixture.substrate.socketPath}",
                lines.firstOrNull(),
                "the first line names the socket the service listens on",
            )
            assertTrue(
                lines.any { it == "trust-profile trusted-local" },
                "the boundary the service declares was printed",
            )
            assertTrue(
                lines.any { it == "runs none: this service answers questions and starts no run" },
                "what the service may start was printed",
            )
            assertEquals(1, transport.closeAttempts.get(), "the server was closed exactly once")
            assertEquals(1, telemetry.closes.get(), "the telemetry was exported exactly once")
        } finally {
            runCatching { fixture.composed.close() }
        }
    }

    /**
     * The interleaved sequence: serving is blocked inside the transport
     * when the closing that belongs to a shutdown asks first. The pieces
     * are given back by that closing, and when the serving then ends, the
     * way out asks for the same closing without giving anything back a
     * second time.
     */
    @Test
    fun `a closing asked while serving is still in flight is not repeated on the way out`(
        @TempDir root: Path,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val transport = BlockingTransport(entered, release)
        val telemetry = CountingTelemetry()
        val fixture = fixture(root, transport, telemetry)
        val captured = ByteArrayOutputStream()
        val out = PrintStream(captured, true, "UTF-8")
        val exit = AtomicReference<CliExit?>()
        val failure = AtomicReference<Throwable?>()
        try {
            val serving = thread {
                try {
                    exit.set(
                        ServeLifetime.serveUntilStopped(
                            fixture.composed,
                            fixture.substrate,
                            ServiceTrustProfile.TrustedLocal,
                            fixture.authorizationPath,
                            fixture.policy,
                            out,
                            ServeSessionModes.LocalStore,
                        ),
                    )
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the serving reached the transport")

            fixture.composed.close()

            assertEquals(
                1,
                transport.closeAttempts.get(),
                "the closing asked first gave the server back",
            )
            assertEquals(1, telemetry.closes.get(), "the telemetry was exported exactly once")

            release.countDown()
            serving.join(10_000L)

            assertFalse(serving.isAlive, "the serving ended once the transport was released")
            assertNull(failure.get(), "the way out told no failure")
            assertEquals(CliExit.Success("the service stopped"), exit.get())
            assertEquals(
                1,
                transport.closeAttempts.get(),
                "the way out did not close the server a second time",
            )
            assertEquals(
                1,
                telemetry.closes.get(),
                "the way out did not export the telemetry a second time",
            )
        } finally {
            release.countDown()
            runCatching { fixture.composed.close() }
        }
    }

    /**
     * The failing sequence: the server cannot be closed, and serving ends.
     * The failure is told by step once, and the pieces behind the server —
     * the children, the store and the telemetry — are still given back.
     */
    @Test
    fun `a server that cannot be closed still gives back every piece behind it`(
        @TempDir root: Path,
    ) {
        val transport = FailingTransport()
        val telemetry = CountingTelemetry()
        val fixture = fixture(root, transport, telemetry)
        val captured = ByteArrayOutputStream()
        val out = PrintStream(captured, true, "UTF-8")
        try {
            val told = assertThrows(ServeCompositionCloseException::class.java) {
                ServeLifetime.serveUntilStopped(
                    fixture.composed,
                    fixture.substrate,
                    ServiceTrustProfile.TrustedLocal,
                    fixture.authorizationPath,
                    fixture.policy,
                    out,
                    ServeSessionModes.LocalStore,
                )
            }

            assertEquals(listOf("server"), told.failures.map { it.step })
            assertInstanceOf(ServiceServerCloseException::class.java, told.cause)
            assertEquals(1, transport.closeAttempts.get(), "the broken server was attempted once")
            assertEquals(
                1,
                telemetry.closes.get(),
                "the telemetry behind the failed server was still exported once",
            )
            val lines = captured.toString("UTF-8").lines().filter { it.isNotEmpty() }
            assertEquals(
                "pipelinek service listening on ${fixture.substrate.socketPath}",
                lines.firstOrNull(),
                "the service announced itself before the closing failed",
            )
        } finally {
            runCatching { fixture.composed.close() }
        }
    }

    /** What a row composes around the serving under trial. */
    private class Fixture(
        val composed: ServeComposition.Composed,
        val substrate: ServeSubstrate,
        val authorizationPath: Path,
        val policy: ServiceRunDeclaration,
    )

    /** The composed service over [transport] and [telemetry], with the substrate and policy it serves under. */
    private fun fixture(root: Path, transport: ServiceTransport, telemetry: PipelineTelemetry): Fixture {
        val store = SqliteEventStore(root.resolve("events.db").toString())
        val server = ServiceServer(
            transport,
            operations(),
            streets(),
            authorizations(),
        )
        val composed = ServeComposition.Composed(
            server = server,
            supervisor = supervisor(root),
            store = store,
            storePurpose = EventStorePurpose.Read,
            authorizationCount = 1,
            credentials = null,
            telemetry = telemetry,
        )
        val substrate = ServeSubstrate(
            dbPath = root.resolve("events.db").toString(),
            dbAbsolute = root.resolve("events.db"),
            controlRoot = root.resolve("control").toString(),
            controlAbsolute = root.resolve("control"),
            controlRootPath = root.resolve("control"),
            socketAbsolute = root.resolve("service.sock"),
            socketPath = root.resolve("service.sock").toString(),
        )
        val policy = ServiceRunDeclaration(
            scriptsRoot = null,
            workspacesRoot = null,
            deadlineMillis = DEFAULT_RUN_DEADLINE_MILLIS,
            startDeadlineMillis = DEFAULT_START_DEADLINE_MILLIS,
            maxSupervisedRuns = DEFAULT_MAX_SUPERVISED_RUNS,
            allowNetwork = false,
            registry = registryOf(root),
        )
        return Fixture(composed, substrate, root.resolve("authorizations.txt"), policy)
    }

    /** The supervisor of [root], over a port no row starts a child on. */
    private fun supervisor(root: Path): ServiceRunSupervisor {
        val scripts = Files.createDirectories(root.resolve("scripts"))
        Files.writeString(scripts.resolve("build.kts"), "print(1)")
        return ServiceRunSupervisor(
            admission = ServiceStartAdmission(scripts, null),
            runPolicy = ServiceRunPolicy(
                eventStore = root.resolve("events.db").toString(),
                controlRoot = root.resolve("control").toString(),
                deadlineMillis = 60_000L,
                allowNetwork = false,
            ),
            command = ServiceCommand(
                javaBinary = "/usr/bin/java",
                classpath = "/tmp/classpath",
                mainClass = "dev.rubentxu.pipeline.v2.application.MainKt",
            ),
            port = IdlePort(),
            registry = registryOf(root),
            limits = ServiceStartLimits(),
            supervisionRoot = root.resolve("supervisions"),
            closer = RecordingCloser(),
            shutdownWaitMillis = 400L,
        )
    }

    /** The record of the starts of [root], as the supervisor and the policy read it. */
    private fun registryOf(root: Path): ServiceStartRegistry {
        val reading = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))
        return assertInstanceOf(ServiceStartRegistryReading.Read::class.java, reading).registry
    }

    /** The authorizations of a service with one operator token. */
    private fun authorizations(): ServiceAuthorizations =
        ServiceAuthorizations.of(listOf(ServiceAuthorization("token-1", "operator", ServiceScope.All)))

    /** The operations a lifetime never asks, over a port that is never asked. */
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

    /** A port no row starts a child on: it answers at once and appends nothing. */
    private class IdlePort : DurableTaskRuntime {
        override suspend fun execute(
            request: TaskExecutionRequest,
            outputSink: ExecutionOutputSink,
        ): TaskExecutionResult = TaskExecutionResult(exitCode = 0, startedAtEpochMs = 0L, endedAtEpochMs = 0L)
    }

    /** A closer that keeps what it was asked to write, so a row does not need a second store lane. */
    private class RecordingCloser : SupervisedRunCloser {
        private val ends = ConcurrentHashMap<String, SupervisedRunEnd>()

        override fun closeWithoutTerminal(runId: String, end: SupervisedRunEnd): SupervisedRunClosure {
            ends[runId] = end
            return SupervisedRunClosure.Closed("event-of-the-lane")
        }
    }

    /** A port that is never asked, because these rows are about the lifetime. */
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

    /** A transport with no connection to give: serving ends as soon as it starts. */
    private class ImmediateTransport : ServiceTransport {
        val closeAttempts = AtomicInteger(0)

        override fun accept(): ServiceConnection? = null

        override fun close() {
            closeAttempts.incrementAndGet()
        }
    }

    /** A transport whose accept blocks until the row releases it, so a closing can interleave. */
    private class BlockingTransport(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : ServiceTransport {
        val closeAttempts = AtomicInteger(0)

        override fun accept(): ServiceConnection? {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            return null
        }

        override fun close() {
            closeAttempts.incrementAndGet()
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

    /** A telemetry that produces nothing and counts its closings. */
    private class CountingTelemetry : PipelineTelemetry by NoopPipelineTelemetry {
        val closes = AtomicInteger(0)

        override fun close() {
            closes.incrementAndGet()
        }
    }
}
