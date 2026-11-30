package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.durable.DurableStores
import dev.rubentxu.pipeline.v2.events.durable.EventStoreAdmission
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.admitEventStore
import dev.rubentxu.pipeline.v2.runtime.capture.StashFileContent
import dev.rubentxu.pipeline.v2.runtime.capture.StashImportManifest
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeObservation
import dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.ProcessDurableTaskRuntime
import dev.rubentxu.pipeline.v2.service.ServiceAnswer
import dev.rubentxu.pipeline.v2.service.ServiceClient
import dev.rubentxu.pipeline.v2.service.ServiceProtocol
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import dev.rubentxu.pipeline.v2.service.ServiceRunStart
import dev.rubentxu.pipeline.v2.service.ServiceStreet
import dev.rubentxu.pipeline.v2.service.ServiceStreetItem
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * A stash handed to a NEW run through the service, restored by that run's own `unstash`.
 *
 * The facts are about a machine: a real socket, a real child that verifies and places the
 * import before it prints its receipt, and a real step that reads the restored file. A start
 * the service answers is a start whose stash is already in place; an import whose bytes are
 * not the declared ones never becomes a run.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class StashImportIntegrationTest {

    @TempDir
    lateinit var root: Path

    private lateinit var db: Path
    private lateinit var control: Path
    private lateinit var scripts: Path
    private lateinit var workspaces: Path
    private lateinit var socket: Path

    private val clock: Clock = FixedClock

    @BeforeEach
    fun material() {
        db = root.resolve("store.db")
        control = Files.createDirectories(root.resolve("control"))
        scripts = Files.createDirectories(root.resolve("scripts"))
        workspaces = Files.createDirectories(root.resolve("workspaces"))
        socket = root.resolve("service.sock")
        Files.writeString(
            scripts.resolve("restore.pipeline.kts"),
            "pipeline {\n" +
                "    stages {\n" +
                "        stage(\"restore\") {\n" +
                "            unstash(\"bundle\")\n" +
                "            sh(\"cat out/app.txt\")\n" +
                "        }\n" +
                "    }\n" +
                "}\n",
        )
        val admission = admitEventStore(db.toString(), EventStorePurpose.Produce)
        val writable = (admission as EventStoreAdmission.Admitted).store
        DurableStores.open(writable, control, clock)
        writable.close()
    }

    @Test
    fun `an imported stash is in place when the start is answered and the run restores it`() {
        writeImport("bundle-import", PAYLOAD)
        val service = start()
        try {
            val answer = client().startRun(
                script = "restore.pipeline.kts",
                idempotencyKey = "key-import",
                stashes = listOf("bundle-import"),
            )

            val started = assertInstanceOf(
                ServiceRunStart::class.java,
                assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value,
            )
            assertTrue(
                Files.isRegularFile(control.resolve("stashes/${started.runId}/bundle/gen-1/MANIFEST.json")),
                "the import is the first generation of the name in the new run before the answer",
            )
            assertInstanceOf(TerminalObservation.Succeeded::class.java, awaitTerminal(started.runId))
            assertTrue(outputOf(started.runId).contains(PAYLOAD), "the step read the restored bytes")
        } finally {
            service.stop()
        }
    }

    @Test
    fun `an import whose bytes are not the declared ones never becomes a run`() {
        val directory = writeImport("tampered-import", PAYLOAD)
        Files.writeString(directory.resolve("files/out/app.txt"), "tampered")
        val service = start()
        try {
            val answer = client().startRun(
                script = "restore.pipeline.kts",
                idempotencyKey = "key-tampered",
                stashes = listOf("tampered-import"),
            )

            val refusal = assertInstanceOf(ServiceAnswer.Refused::class.java, answer).refusal
            assertInstanceOf(ServiceRefusal.RunStartRefused::class.java, refusal)
        } finally {
            service.stop()
        }
    }

    private fun writeImport(name: String, text: String): Path {
        val bytes = text.toByteArray()
        val directory = workspaces.resolve(name)
        StashImportManifest.write(
            directory,
            "bundle",
            listOf(StashFileContent("out/app.txt", Sha256.ofBytes(bytes), executable = false, bytes = bytes)),
        )
        return directory
    }

    private fun outputOf(runId: String): String {
        val answer = client().output(runId)
        val street = assertInstanceOf(
            ServiceStreet::class.java,
            assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value,
        )
        val text = StringBuilder()
        street.use {
            while (true) {
                when (val item = it.next()) {
                    is ServiceStreetItem.Record -> {
                        val document = item.document
                        val line = document["text"]?.jsonPrimitive?.content
                        if (document["channel"]?.jsonPrimitive?.content == "stdout" && line != null) {
                            text.append(line).append('\n')
                        }
                    }
                    is ServiceStreetItem.End -> return text.toString()
                    is ServiceStreetItem.Refused -> error("the street was refused: ${item.refusal}")
                    null -> return text.toString()
                }
            }
        }
    }

    private fun awaitTerminal(runId: String): TerminalObservation {
        val deadline = System.currentTimeMillis() + TERMINAL_DEADLINE_MILLIS
        while (System.currentTimeMillis() < deadline) {
            val answer = client().runState(runId)
            if (answer is ServiceAnswer.Answered) {
                val observation = answer.value
                if (observation is RuntimeObservation.Terminal) return observation.terminal
            }
            Thread.sleep(500L)
        }
        error("the run $runId did not finish in time")
    }

    private inner class Service(
        private val server: ServiceServer,
        private val store: dev.rubentxu.pipeline.v2.events.durable.SqliteEventStore,
        private val supervisor: ServiceRunSupervisor,
    ) {
        private val thread = Thread({ server.serve() }, "service-under-test").apply {
            isDaemon = true
            start()
        }

        fun stop() {
            server.close()
            supervisor.close()
            thread.join(10_000L)
            store.close()
        }
    }

    private fun start(): Service {
        val admission = admitEventStore(db.toString(), EventStorePurpose.Read)
        val store = (admission as EventStoreAdmission.Admitted).store
        val supervisionRoot = root.resolve("supervisions")
        val registry = when (val read = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))) {
            is ServiceStartRegistryReading.Read -> read.registry
            is ServiceStartRegistryReading.Refused -> error(read.detail)
        }
        val supervisor = ServiceRunSupervisor(
            admission = ServiceStartAdmission(scripts, workspaces),
            runPolicy = ServiceRunPolicy(
                eventStore = db.toAbsolutePath().toString(),
                controlRoot = control.toAbsolutePath().toString(),
                deadlineMillis = 240_000L,
                allowNetwork = false,
            ),
            command = ServiceRunCommand(
                javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                classpath = System.getProperty("java.class.path"),
                mainClass = "dev.rubentxu.pipeline.v2.application.MainKt",
            ),
            port = ProcessDurableTaskRuntime(supervisionRoot, clock),
            registry = registry,
            limits = ServiceStartLimits(maxSupervisedRuns = 2, startDeadlineMillis = 120_000L),
            supervisionRoot = supervisionRoot,
        )
        val operations = ServiceOperations(
            introspection = composeRuntimeIntrospectionPort(eventStore = store, controlRoot = control, clock = clock),
            substrate = {
                ServiceSubstrate(
                    eventStore = db.toString(),
                    controlRoot = control.toString(),
                    eventStorePresent = Files.exists(db),
                    controlRootPresent = Files.exists(control),
                )
            },
            starts = supervisor,
            cancellations = null,
        )
        val stores = DurableStores.open(store, control, clock)
        val streets = ServiceSubscription(
            lanes = ComposeLanes.forService(store, control),
            events = composeEventRecordReadPort(store, stores.lease),
        )
        val authorizations = ServiceAuthorizations.of(
            listOf(
                ServiceAuthorization(
                    TOKEN,
                    "starter",
                    ServiceScope.WithRights(ServiceScope.All, setOf(ServiceScope.Right.Start)),
                ),
            ),
        )
        return Service(
            ServiceServer(UnixSocketTransport.bind(socket), operations, streets, authorizations),
            store,
            supervisor,
        )
    }

    private fun client(): ServiceClient = ServiceClient(
        endpoint = socket,
        credential = TOKEN,
        deadline = java.time.Duration.ofSeconds(240),
        schema = ServiceProtocol.SCHEMA,
    )

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    private companion object {
        const val TOKEN: String = "token-of-the-starter"
        const val PAYLOAD: String = "the-imported-payload"
        const val TERMINAL_DEADLINE_MILLIS: Long = 180_000L
    }
}
