package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.events.durable.DurableStores
import dev.rubentxu.pipeline.v2.events.durable.EventStoreAdmission
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.admitEventStore
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeObservation
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.ProcessDurableTaskRuntime
import dev.rubentxu.pipeline.v2.service.ServiceAnswer
import dev.rubentxu.pipeline.v2.service.ServiceClient
import dev.rubentxu.pipeline.v2.service.ServiceProtocol
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import dev.rubentxu.pipeline.v2.service.ServiceRunStart
import dev.rubentxu.pipeline.v2.service.ServiceStreet
import dev.rubentxu.pipeline.v2.service.ServiceStreetItem
import dev.rubentxu.pipeline.v2.service.ServiceToolDenial
import dev.rubentxu.pipeline.v2.service.ServiceToolPoll
import dev.rubentxu.pipeline.v2.service.closeToolProvider
import dev.rubentxu.pipeline.v2.service.denyTool
import dev.rubentxu.pipeline.v2.service.grantTool
import dev.rubentxu.pipeline.v2.service.pollToolProvider
import dev.rubentxu.pipeline.v2.service.registerToolProvider
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A controller that holds the tool releases of a run, over a real socket and with a real child.
 *
 * ## The guarantee under trial
 *
 * That the release a controller hands out is the one the `withTools` scope of the run
 * activates —the tool resolves by name inside the scope— that the acquisition and its release
 * are attended by the session the run asked, under the correlation of the run, and that a
 * controller that denies or disappears leaves the run refused by name instead of resolved
 * from the local installations: the probe exists on this machine the whole time, so only
 * the answers of the controller can explain the outcomes.
 *
 * ## Why this is an integration test
 *
 * The claim crosses every seam of the feature: the typed client registers and polls, the
 * service holds the session, the supervisor binds the lease, the broker of the child asks
 * and is answered, and the shell launches with the descriptor the controller sent. Only a
 * run that reaches a real process says all of them agree.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class ToolProviderIntegrationTest {

    @TempDir
    lateinit var root: Path

    /** The store the service reads and the run writes. */
    private lateinit var db: Path

    /** The control root the service reads and the run writes. */
    private lateinit var control: Path

    /** The directory of the scripts a client may name. */
    private lateinit var scripts: Path

    /** The installation of the probe release the controller hands out. */
    private lateinit var installation: Path

    private var service: Service? = null

    @BeforeEach
    fun arrange() {
        db = root.resolve("events.sqlite")
        control = Files.createDirectories(root.resolve("control"))
        scripts = Files.createDirectories(root.resolve("scripts"))
        installation = Files.createDirectories(root.resolve("tools/probe/1"))
        val bin = Files.createDirectories(installation.resolve("bin"))
        val executable = bin.resolve("probe-version")
        Files.writeString(executable, "#!/bin/sh\necho probe-1-ready\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.writeString(
            scripts.resolve(SCRIPT_NAME),
            """
            pipeline {
                stages {
                    stage("eager") {
                        withTools(dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement("probe", "1")) {
                            sh("probe-version")
                            sh("printenv PROBE_HOME")
                        }
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        val admission = admitEventStore(db.toString(), EventStorePurpose.Produce)
        val writable = (admission as EventStoreAdmission.Admitted).store
        DurableStores.open(writable, control, FixedClock)
        writable.close()
    }

    @AfterEach
    fun stopService() {
        service?.stop()
        service = null
    }

    @Test
    fun `a run under a tool controller acquires the release, runs with it and releases it`() {
        service = start(toolSessions = true)
        val controller = Controller()
        controller.register()

        val startAnswer = client().startRun(SCRIPT_NAME, toolProvider = PROVIDER)
        val started = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            startAnswer,
            "the run was not started under the tool provider: $startAnswer",
        ).value as ServiceRunStart
        assertEquals(PROVIDER, started.toolProvider, "the answer names the provider it bound")
        controller.answerRequests()

        val terminal = awaitTerminal(started.runId)
        assertTrue(
            terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Succeeded,
            "the run did not succeed: $terminal acquisitions=${controller.acquisitions} " +
                "raw=${rawOutputOf(started.runId).take(4000)} tree=${supervisionEvidenceOf().take(4000)}",
        )
        val released = controller.awaitRelease()
        val output = outputOf(started.runId)
        assertTrue(output.contains(READY_MARK), "the step ran with the handed-out release: $output")
        assertTrue(
            output.contains(installation.toAbsolutePath().normalize().toString()),
            "the export of the descriptor reached the step: $output",
        )

        assertEquals(1, controller.acquisitions.size, "exactly one acquisition was asked")
        val acquisition = controller.acquisitions.single()
        assertEquals(started.correlationId, acquisition.correlationId, "the ask names the run that asked")
        assertEquals("probe", acquisition.requirement.name)
        assertEquals("1", acquisition.requirement.version)
        assertEquals(acquisition.idempotencyKey, released.idempotencyKey, "the release is of the acquisition that was asked")
        assertEquals(started.correlationId, released.correlationId)
        controller.stop()
    }

    @Test
    fun `a tool the controller does not hand out fails the run by name although it is installed`() {
        service = start(toolSessions = true)
        val controller = Controller(behavior = Behavior.DenyNotInstalled)
        controller.register()

        val started = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            client().startRun(SCRIPT_NAME, toolProvider = PROVIDER),
        ).value as ServiceRunStart
        controller.answerRequests()
        val terminal = awaitTerminal(started.runId)
        controller.stop()

        assertTrue(terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Failed, "the run did not fail: $terminal")
        val output = outputOf(started.runId)
        assertTrue(
            supervisionEvidenceOf().contains("is not installed"),
            "the run was refused the tool by name and not resolved locally: ${supervisionEvidenceOf().take(4000)}",
        )
        assertFalse(output.contains(READY_MARK), "the step never ran: $output")
        assertEquals(1, controller.acquisitions.size)
        assertTrue(controller.releases.isEmpty(), "nothing was acquired, so nothing was released")
    }

    @Test
    fun `a controller that disappears leaves the waiting run refused instead of answered locally`() {
        service = start(toolSessions = true)
        val controller = Controller(behavior = Behavior.CloseOnAcquire)
        controller.register()

        val started = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            client().startRun(SCRIPT_NAME, toolProvider = PROVIDER),
        ).value as ServiceRunStart
        controller.answerRequests()
        val terminal = awaitTerminal(started.runId)
        controller.stop()

        assertTrue(terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Failed, "the run did not fail: $terminal")
        assertFalse(
            outputOf(started.runId).contains(READY_MARK),
            "the step never ran with a locally resolved release",
        )
    }

    @Test
    fun `a service without tool sessions refuses the operations and a start that names one, by the name of the capability`() {
        service = start(toolSessions = false)

        val registration = client().registerToolProvider(PROVIDER)
        val refused = assertInstanceOf(ServiceAnswer.Refused::class.java, registration)
        assertEquals(
            ServiceRefusal.ToolProviderRefused(
                ToolProviderOperations.REASON_NOT_COMPOSED,
                "this service was not started to serve tool sessions",
            ),
            refused.refusal,
            "the missing capability is named, so the client does not confuse it with a refused name",
        )

        val start = client().startRun(SCRIPT_NAME, toolProvider = PROVIDER)
        val startRefused = assertInstanceOf(ServiceAnswer.Refused::class.java, start)
        assertEquals(
            "tool-sessions-not-composed",
            (startRefused.refusal as ServiceRefusal.ToolProviderRefused).reason,
            "a start that names a provider of a service without the capability is refused by that name",
        )
    }

    /** What the controller does when a run asks it for a tool. */
    private enum class Behavior {
        /** Hand out the installed release. */
        Grant,

        /** Refuse to hand it out. */
        DenyNotInstalled,

        /** Close the session without answering: the controller is gone. */
        CloseOnAcquire,
    }

    /**
     * A controller that keeps the releases of the runs it starts, in a thread of its own.
     *
     * It polls its session the whole time, grants or denies each acquisition by [behavior] and
     * records every acquisition and release it attends, so the test can read what the run asked
     * rather than trusting what the run says it asked.
     */
    private inner class Controller(
        private val behavior: Behavior = Behavior.Grant,
    ) {

        /** The identifier of the session this controller registered. */
        var sessionId: String = ""
            private set

        /** The acquisitions attended, in the order they were asked. */
        val acquisitions = CopyOnWriteArrayList<ServiceToolPoll.Acquire>()

        /** The releases attended, in the order they were asked. */
        val releases = CopyOnWriteArrayList<ServiceToolPoll.Release>()

        private val stopped = AtomicBoolean(false)
        private var thread: Thread? = null

        /** Registers the session every test of this controller works under. */
        fun register(): dev.rubentxu.pipeline.v2.service.ServiceProviderSession {
            val answer = assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                client().registerToolProvider(PROVIDER),
                "the controller could not register its tool provider session",
            )
            val session = answer.value as dev.rubentxu.pipeline.v2.service.ServiceProviderSession
            sessionId = session.sessionId
            return session
        }

        /** Starts attending the session in its own thread. */
        fun answerRequests() {
            thread = Thread({ attend() }, "tool-controller").apply {
                isDaemon = true
                start()
            }
        }

        private fun attend() {
            val controller = client()
            while (!stopped.get()) {
                when (val outcome = controller.pollToolProvider(sessionId, 500L)) {
                    is ServiceAnswer.Answered -> when (val poll = outcome.value) {
                        is ServiceToolPoll.Acquire -> {
                            acquisitions += poll
                            when (behavior) {
                                Behavior.Grant -> controller.grantTool(
                                    sessionId,
                                    poll.requestId,
                                    REVISION,
                                    materialization(),
                                )

                                Behavior.DenyNotInstalled -> controller.denyTool(
                                    sessionId,
                                    poll.requestId,
                                    ServiceToolDenial.NotInstalled,
                                )

                                Behavior.CloseOnAcquire -> {
                                    controller.closeToolProvider(sessionId)
                                    return
                                }
                            }
                        }

                        is ServiceToolPoll.Release -> releases += poll
                        ServiceToolPoll.Idle -> Unit
                    }

                    else -> {
                        if (!stopped.get()) Thread.sleep(50L)
                    }
                }
            }
        }

        /** The descriptor of the installed release this controller holds. */
        private fun materialization(): ToolMaterialization = ToolMaterialization(
            release = ToolRelease("probe", "1", Digest(DIGEST)),
            root = installation.toAbsolutePath().normalize().toString(),
            binDirectories = listOf(installation.resolve("bin").toAbsolutePath().normalize().toString()),
            exports = mapOf("PROBE_HOME" to installation.toAbsolutePath().normalize().toString()),
        )

        /** The release notice, waited for until it arrives or the wait runs out. */
        fun awaitRelease(): ServiceToolPoll.Release {
            val deadline = System.currentTimeMillis() + TERMINAL_DEADLINE_MILLIS
            while (System.currentTimeMillis() < deadline) {
                releases.firstOrNull()?.let { return it }
                Thread.sleep(TERMINAL_POLL_MILLIS)
            }
            error("no release was attended by the controller")
        }

        /** Stops attending and closes the session. */
        fun stop() {
            stopped.set(true)
            thread?.join(10_000L)
            thread = null
        }
    }

    /** The terminal observation of [runId], asked for until it arrives. */
    private fun awaitTerminal(runId: String): RuntimeObservation.Terminal {
        val deadline = System.currentTimeMillis() + TERMINAL_DEADLINE_MILLIS
        while (System.currentTimeMillis() < deadline) {
            val answer = client().runState(runId)
            if (answer is ServiceAnswer.Answered && answer.value is RuntimeObservation.Terminal) {
                return answer.value as RuntimeObservation.Terminal
            }
            Thread.sleep(TERMINAL_POLL_MILLIS)
        }
        error("the run $runId did not finish in time")
    }

    /**
     * The evidence the supervisions left: what the child itself said when it failed.
     *
     * A run refused a tool ends before its first step writes anything, so its street is
     * empty and the refusal is only in the log of the child that ran it.
     */
    private fun supervisionEvidenceOf(): String {
        val directory = root.resolve("supervisions")
        if (!Files.exists(directory)) return "(absent)"
        val text = StringBuilder()
        Files.walk(directory).use { paths ->
            paths.filter { Files.isRegularFile(it) }.forEach { file ->
                text.append(Files.readString(file).take(600).replace("\n", " "))
                text.append(" | ")
            }
        }
        return text.toString()
    }

    /** Every document of the street of [runId] as text, failure facts included. */
    private fun rawOutputOf(runId: String): String {
        val street = assertInstanceOf(
            ServiceStreet::class.java,
            assertInstanceOf(ServiceAnswer.Answered::class.java, client().output(runId)).value,
        )
        val text = StringBuilder()
        street.use {
            while (true) {
                when (val item = it.next()) {
                    is ServiceStreetItem.Record -> text.append(item.document.toString()).append('\n')
                    is ServiceStreetItem.End -> return text.toString()
                    is ServiceStreetItem.Refused -> error("the street was refused: ${item.refusal}")
                    null -> return text.toString()
                }
            }
        }
    }

    /** The stdout and the stderr of [runId], read over the socket. */
    private fun outputOf(runId: String): String {
        val street = assertInstanceOf(
            ServiceStreet::class.java,
            assertInstanceOf(ServiceAnswer.Answered::class.java, client().output(runId)).value,
        )
        val text = StringBuilder()
        street.use {
            while (true) {
                when (val item = it.next()) {
                    is ServiceStreetItem.Record -> {
                        val channel = item.document["channel"]?.jsonPrimitive?.content
                        val line = item.document["text"]?.jsonPrimitive?.content
                        if ((channel == "stdout" || channel == "stderr") && line != null) {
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

    /** A client that presents the starter token to the service. */
    private fun client(): ServiceClient = ServiceClient(
        endpoint = root.resolve("service.sock"),
        credential = STARTER_TOKEN,
        deadline = java.time.Duration.ofSeconds(240),
        schema = ServiceProtocol.SCHEMA,
    )

    /** The service, over a real socket, and the way to stop it. */
    private inner class Service(
        private val server: ServiceServer,
        private val store: dev.rubentxu.pipeline.v2.events.durable.SqliteEventStore,
        private val supervisor: ServiceRunSupervisor,
    ) {

        private val thread = Thread({ server.serve() }, "service-under-test").apply {
            isDaemon = true
            start()
        }

        /** Stops the service and the runs it supervises. */
        fun stop() {
            server.close()
            supervisor.close()
            thread.join(10_000L)
            store.close()
        }
    }

    /**
     * Starts the service over a real socket, with the real supervisor.
     *
     * With [toolSessions] the service serves the sessions of the tool providers; without it
     * the registry does not exist and the capability is refused by name. No credential grant
     * is given to the client: the run needs none.
     */
    private fun start(toolSessions: Boolean): Service {
        val admission = admitEventStore(db.toString(), EventStorePurpose.Read)
        val store = (admission as EventStoreAdmission.Admitted).store
        val supervisionRoot = root.resolve("supervisions")
        val registry = when (val read = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))) {
            is ServiceStartRegistryReading.Read -> read.registry
            is ServiceStartRegistryReading.Refused -> error(read.detail)
        }
        val sessions = if (toolSessions) ToolProviderSessions() else null
        val authorizations = ServiceAuthorizations.of(
            listOf(
                ServiceAuthorization(
                    STARTER_TOKEN,
                    "starter",
                    ServiceScope.WithRights(ServiceScope.All, setOf(ServiceScope.Right.Start)),
                ),
            ),
        )
        val supervisor = ServiceRunSupervisor(
            admission = ServiceStartAdmission(scripts, null),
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
            port = ProcessDurableTaskRuntime(supervisionRoot, FixedClock),
            registry = registry,
            limits = ServiceStartLimits(maxSupervisedRuns = 2, startDeadlineMillis = 120_000L),
            supervisionRoot = supervisionRoot,
            collaborators = ServiceCollaborators(
                brokers = RunBrokerFactory(
                    root.resolve("brokers"),
                    provider = null,
                    grantsOf = authorizations::grantsOfDigest,
                ),
                toolSessions = sessions,
            ),
        )
        val operations = ServiceOperations(
            introspection = composeRuntimeIntrospectionPort(
                eventStore = store,
                controlRoot = control,
                clock = FixedClock,
            ),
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
            providers = ConfigurationProviderSessions(),
            configurations = RunConfigurationLocator(supervisionRoot, EventStoreRunCorrelationReader(db.toString())),
            credentialSessions = null,
            toolSessions = sessions,
        )
        val stores = DurableStores.open(store, control, FixedClock)
        val streets = ServiceSubscription(
            lanes = ComposeLanes.forService(store, control),
            events = composeEventRecordReadPort(store, stores.lease),
        )
        val transport = UnixSocketTransport.bind(root.resolve("service.sock"))
        return Service(
            ServiceServer(transport, operations, streets, authorizations),
            store,
            supervisor,
        )
    }

    /** The clock this lane stamps its material with: it does not move. */
    private object FixedClock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    private companion object {
        /** The token of the client that may only start runs. */
        private const val STARTER_TOKEN: String = "token-of-the-starter"

        /** The name of the tool provider the controllers register. */
        private const val PROVIDER: String = "tools"

        /** The name of the script under trial. */
        private const val SCRIPT_NAME: String = "tools.pipeline.kts"

        /** The digest of the installed probe release. */
        private const val DIGEST: String = "sha256:probe-1"

        /** The revision of the definition the controller reads the descriptor from. */
        private const val REVISION: String = "rev-1"

        /** What the probe prints when the scope runs with it activated. */
        private const val READY_MARK: String = "probe-1-ready"

        /** How long a terminal observation may take to arrive, in milliseconds. */
        private const val TERMINAL_DEADLINE_MILLIS: Long = 180_000L

        /** How often a terminal observation is asked for, in milliseconds. */
        private const val TERMINAL_POLL_MILLIS: Long = 200L
    }
}
