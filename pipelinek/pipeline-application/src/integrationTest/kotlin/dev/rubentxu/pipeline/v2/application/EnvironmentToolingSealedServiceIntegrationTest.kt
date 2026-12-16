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
import dev.rubentxu.pipeline.v2.service.ServiceAnswer
import dev.rubentxu.pipeline.v2.service.ServiceClient
import dev.rubentxu.pipeline.v2.service.ServiceProtocol
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import dev.rubentxu.pipeline.v2.service.ServiceRunStart
import dev.rubentxu.pipeline.v2.service.ServiceStreet
import dev.rubentxu.pipeline.v2.service.ServiceStreetItem
import dev.rubentxu.pipeline.v2.service.ServiceToolDenial
import dev.rubentxu.pipeline.v2.service.ServiceToolPoll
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tools pinned inside a `withEnvironment` definition, against the sealed service composed for real.
 *
 * ## The guarantee under trial
 *
 * That a run started through the sealed composition —the one the operator opens with the
 * credential sessions, where every run is brokered— can activate the tools its environment
 * definition pins through the tool controller the run names: the definition resolves in the
 * child from the catalogue the service was configured with, each pinned tool is acquired from
 * the controller by name under the correlation of the run, and a denial leaves the run refused
 * by name instead of resolved from the installations of this machine. The probe release exists
 * on this machine the whole time, so only the answers of the controller can explain where the
 * tool came from.
 *
 * ## Why this instrument
 *
 * The service is composed by the real composition root with the credential sessions open and
 * no tool flag: the way a sealed service is launched. The claim crosses every seam: the typed
 * client registers and polls, the supervisor binds the lease, the catalogue reaches the child,
 * the broker of the child asks and is answered, and the shell launches with the descriptor the
 * controller sent. Only a run that reaches a real process says all of them agree.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class EnvironmentToolingSealedServiceIntegrationTest {

    @TempDir
    lateinit var root: Path

    /** The store the service reads and the run writes. */
    private lateinit var db: Path

    /** The control root the service reads and the run writes. */
    private lateinit var control: Path

    /** The directory of the scripts a client may name. */
    private lateinit var scripts: Path

    /** The socket the service listens on. */
    private lateinit var socket: Path

    /** The installation of the probe release the controller hands out. */
    private lateinit var installation: Path

    private var service: ServeComposition.Composed? = null
    private var thread: Thread? = null

    /** How many times composing the service was asked to open the local credential store. */
    private val storeOpenings = AtomicInteger(0)

    @BeforeEach
    fun arrange() {
        db = root.resolve("events.sqlite")
        control = Files.createDirectories(root.resolve("control"))
        scripts = Files.createDirectories(root.resolve("scripts"))
        socket = root.resolve("service.sock")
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
                        withEnvironment(dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference("probe-env", revision = "1")) {
                            sh("probe-version")
                            sh("printenv PROBE_HOME")
                        }
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            scripts.resolve(PLAIN_SCRIPT_NAME),
            """
            pipeline {
                stages {
                    stage("plain") {
                        sh("echo plain-ok")
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            scripts.resolve(ZERO_GRANT_SCRIPT_NAME),
            """
            pipeline {
                stages {
                    stage("eager") {
                        withEnvironment(dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference("probe-env", revision = "1")) {
                            sh("probe-version")
                        }
                        environment("deploy-key", "DEPLOY_KEY") {
                            sh("echo credential-step-ran")
                        }
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        val catalogue = root.resolve("environments.json")
        Files.writeString(
            catalogue,
            """
            {"schema":1,"environments":[
              {"name":"probe-env","revision":"1","tools":[{"name":"probe","version":"1"}]}
            ]}
            """.trimIndent(),
        )
        System.setProperty(CATALOGUE_PROPERTY, catalogue.toString())
        val admission = admitEventStore(db.toString(), EventStorePurpose.Produce)
        val writable = (admission as EventStoreAdmission.Admitted).store
        DurableStores.open(writable, control, FixedClock)
        writable.close()
    }

    @AfterEach
    fun stopService() {
        System.clearProperty(CATALOGUE_PROPERTY)
        service?.close()
        service = null
        thread?.join(10_000L)
        thread = null
    }

    @Test
    fun `an environment that pins a tool activates it through the controller of the sealed service`() {
        start(credentialSessions = true, toolSessions = false)
        val controller = Controller()
        controller.register()

        val started = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            client().startRun(SCRIPT_NAME, toolProvider = PROVIDER),
            "the run was not started under the tool provider",
        ).value as ServiceRunStart
        assertEquals(PROVIDER, started.toolProvider, "the answer names the provider it bound")
        controller.answerRequests()

        val terminal = awaitTerminal(started.runId)
        assertTrue(
            terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Succeeded,
            "the run did not succeed: $terminal acquisitions=${controller.acquisitions} " +
                "evidence=${supervisionEvidenceOf().take(4000)}",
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
    fun `a sealed service that grants no credential executes the remote tool and refuses the credential by the broker name`() {
        start(credentialSessions = true, toolSessions = false, grantCredential = false)
        val controller = Controller()
        controller.register()

        val started = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            client().startRun(ZERO_GRANT_SCRIPT_NAME, toolProvider = PROVIDER),
            "the run was not started under the tool provider with zero credential grants",
        ).value as ServiceRunStart
        assertEquals(PROVIDER, started.toolProvider, "the answer names the provider it bound")
        controller.answerRequests()

        val terminal = awaitTerminal(started.runId)
        controller.stop()

        assertTrue(
            terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Failed,
            "with no credential granted the credential step must fail: $terminal",
        )
        val output = outputOf(started.runId)
        assertTrue(output.contains(READY_MARK), "the remote tool executed before the credential step: $output")
        assertFalse(output.contains("credential-step-ran"), "the credential step never ran")
        val combined = output + supervisionEvidenceOf()
        assertTrue(
            combined.contains("credential-not-granted") ||
                combined.contains("not granted to the client that started"),
            "the broker refused the credential by name instead of a local store answering: ${combined.take(4000)}",
        )
        assertFalse(
            combined.contains("the credential store could not be opened") ||
                combined.contains("the credential store could not be unlocked"),
            "the local credential store was opened to answer the run: ${combined.take(4000)}",
        )
        assertEquals(0, storeOpenings.get(), "composing the sealed service opened the local store")
        assertEquals(1, controller.acquisitions.size, "exactly one tool acquisition was asked")
    }

    @Test
    fun `a tool the controller does not hand out fails the environment by name although it is installed`() {
        start(credentialSessions = true, toolSessions = false)
        val controller = Controller(behavior = Behavior.DenyNotInstalled)
        controller.register()

        val started = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            client().startRun(SCRIPT_NAME, toolProvider = PROVIDER),
        ).value as ServiceRunStart
        controller.answerRequests()
        val terminal = awaitTerminal(started.runId)
        controller.stop()

        assertTrue(
            terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Failed,
            "the run did not fail: $terminal",
        )
        assertTrue(
            supervisionEvidenceOf().contains("is not installed"),
            "the run was refused the tool by name and not resolved locally: ${supervisionEvidenceOf().take(4000)}",
        )
        assertFalse(outputOf(started.runId).contains(READY_MARK), "the step never ran")
        assertEquals(1, controller.acquisitions.size)
        assertTrue(controller.releases.isEmpty(), "nothing was acquired, so nothing was released")
    }

    @Test
    fun `a service started without the sessions refuses a start that names a tool provider before any child`() {
        start(credentialSessions = false, toolSessions = false)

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
        assertFalse(Files.exists(supervisionsDirectory()), "no child was launched for the refused start")

        val plain = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            client().startRun(PLAIN_SCRIPT_NAME),
            "a start that names no provider keeps working without the capability",
        ).value as ServiceRunStart
        val terminal = awaitTerminal(plain.runId)
        assertTrue(
            terminal.terminal is dev.rubentxu.pipeline.v2.runtime.inspect.TerminalObservation.Succeeded,
            "the plain run did not succeed: $terminal",
        )
        assertTrue(outputOf(plain.runId).contains("plain-ok"), "the plain run ran its step")
    }

    /** What the controller does when a run asks it for a tool. */
    private enum class Behavior {
        /** Hand out the installed release. */
        Grant,

        /** Refuse to hand it out. */
        DenyNotInstalled,
    }

    /**
     * A controller that keeps the tool releases of the runs it starts, in a thread of its own.
     *
     * It polls its session the whole time, grants or denies each acquisition by [behavior] and
     * records every acquisition and release it attends.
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
            val outcome = client().registerToolProvider(PROVIDER)
            val answer = assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                outcome,
                "the controller could not register its tool provider session: $outcome",
            )
            val session = answer.value as dev.rubentxu.pipeline.v2.service.ServiceProviderSession
            sessionId = session.sessionId
            return session
        }

        /** Starts attending the session in its own thread. */
        fun answerRequests() {
            thread = Thread({ attend() }, "environment-tool-controller").apply {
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

    /** The directory where the supervisions of this service live. */
    private fun supervisionsDirectory(): Path =
        socket.toAbsolutePath().parent.resolve(SUPERVISION_DIRECTORY)

    /** The evidence the supervisions left: what the child itself said when it failed. */
    private fun supervisionEvidenceOf(): String {
        val directory = supervisionsDirectory()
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
        endpoint = socket,
        credential = STARTER_TOKEN,
        deadline = java.time.Duration.ofSeconds(240),
        schema = ServiceProtocol.SCHEMA,
    )

    /**
     * Starts the service over a real socket, composed by the real composition root.
     *
     * With [credentialSessions] the service is the sealed one: every run is brokered and the
     * local credential store is never opened.
     */
    private fun start(credentialSessions: Boolean, toolSessions: Boolean, grantCredential: Boolean = true) {
        val registry = when (val read = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))) {
            is ServiceStartRegistryReading.Read -> read.registry
            is ServiceStartRegistryReading.Refused -> error(read.detail)
        }
        val composed = composeServiceToServe(
            substrate = ServeSubstrate(
                dbPath = db.toString(),
                dbAbsolute = db,
                controlRoot = control.toString(),
                controlAbsolute = control,
                controlRootPath = control,
                socketAbsolute = socket,
                socketPath = socket.toString(),
            ),
            policy = ServiceRunDeclaration(
                scriptsRoot = scripts,
                workspacesRoot = null,
                deadlineMillis = 240_000L,
                startDeadlineMillis = 120_000L,
                maxSupervisedRuns = 2,
                allowNetwork = false,
                registry = registry,
            ),
            authorizations = ServiceAuthorizations.of(
                listOf(
                    ServiceAuthorization(
                        STARTER_TOKEN,
                        "starter",
                        ServiceScope.WithRights(ServiceScope.All, setOf(ServiceScope.Right.Start)),
                        // The sealed rows grant one credential unless the row asks for zero
                        // permissions; the plain composition grants nothing either way.
                        if (credentialSessions && grantCredential) {
                            setOf(CredentialGrant("deploy-key", BrokeredCredentialKind.STRING))
                        } else {
                            emptySet()
                        },
                    ),
                ),
            ),
            clock = SystemClock(),
            err = java.io.PrintStream(java.io.ByteArrayOutputStream(), true),
            openings = ServeOpenings(
                environment = emptyMap(),
                brokerOpening = {
                    storeOpenings.incrementAndGet()
                    ServiceCredentialAccess.Refused("the local store must not be opened")
                },
                credentialSessions = credentialSessions,
                toolSessions = toolSessions,
            ),
        )
        service = assertInstanceOf(
            ServeComposition.Composed::class.java,
            composed,
            "the service was not composed: $composed",
        )
        thread = Thread({ service?.server?.serve() }, "service-under-test").apply {
            isDaemon = true
            start()
        }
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
        private const val SCRIPT_NAME: String = "env-tools.pipeline.kts"

        /** The name of the script that pins a tool and then binds a credential. */
        private const val ZERO_GRANT_SCRIPT_NAME: String = "env-tools-zero-grants.pipeline.kts"

        /** The name of the script that names no provider. */
        private const val PLAIN_SCRIPT_NAME: String = "plain.pipeline.kts"

        /** The digest of the installed probe release. */
        private const val DIGEST: String = "sha256:probe-1"

        /** The revision of the definition the controller reads the descriptor from. */
        private const val REVISION: String = "rev-1"

        /** What the probe prints when the scope runs with it activated. */
        private const val READY_MARK: String = "probe-1-ready"

        /** The system property that names the catalogue of reusable environments. */
        private const val CATALOGUE_PROPERTY: String = "pipelinek.environments.catalogue"

        /** How long a terminal observation may take to arrive, in milliseconds. */
        private const val TERMINAL_DEADLINE_MILLIS: Long = 180_000L

        /** How often a terminal observation is asked for, in milliseconds. */
        private const val TERMINAL_POLL_MILLIS: Long = 200L
    }
}
