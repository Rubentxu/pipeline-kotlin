package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.credentials.executor.WithCredentialsExecutor
import dev.rubentxu.pipeline.v2.credentials.spi.CredentialMaterialization
import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.credentials.spi.MaterializationKind
import dev.rubentxu.pipeline.v2.credentials.spi.MaterializedCredential
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.DefinitionId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.RunOutcome
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.SourceDescriptor
import dev.rubentxu.pipeline.v2.domain.StageBody
import dev.rubentxu.pipeline.v2.domain.StageId
import dev.rubentxu.pipeline.v2.domain.StageNode
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.StepNode
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.FileBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.SecretFile
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.directive.GateContext
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DefaultEffectReplayPolicy
import dev.rubentxu.pipeline.v2.domain.durable.StrictFingerprintDivergenceDetector
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceOwnership
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StepFailed
import dev.rubentxu.pipeline.v2.events.durable.InMemoryOperationJournal
import dev.rubentxu.pipeline.v2.events.durable.InMemoryReplayCursorStore
import dev.rubentxu.pipeline.v2.events.durable.InMemorySagaObligationStore
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.PluginComposition
import dev.rubentxu.pipeline.v2.runtime.RunPolicy
import dev.rubentxu.pipeline.v2.runtime.RunState
import dev.rubentxu.pipeline.v2.runtime.RuntimeWorkspaceTransport
import dev.rubentxu.pipeline.v2.runtime.SequentialIdGenerator
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.WithCredentialsExecutorScopeAdapter
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.SandboxProfile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

/**
 * The `withEnvironment` scope, run for real through the durable coordinator.
 *
 * ## The guarantee under trial
 *
 * A reference declared in the plan activates, when its body starts, the
 * environment it names: the tool resolves by name, the plain variables and
 * the text and file credentials reach the processes the body launches, and
 * outside the scope none of them is there. A nested activation shadows the
 * outer one and restores it. A credential that cannot be acquired refuses
 * the scope before any child runs and leaves no materialized file behind.
 *
 * ## Why this instrument
 *
 * The claim crosses every seam the feature owns: the payload carries only
 * the pinned reference, the local provider resolves it against the catalogue
 * file, the tool provider verifies the installed release, the credential
 * lease acquires at entry, and the shell launches under the composed
 * environment. Only a run that reaches real processes says all of them
 * agree. The store itself is replaced at its SPI edge, as the credential
 * lanes already do; everything above that edge runs for real.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class WithEnvironmentScopeRuntimeTest {

    @TempDir
    lateinit var temp: Path

    @TempDir
    lateinit var controlRoot: Path

    private val toolsRoot: Path get() = temp.resolve("tools")
    private val materializedDir: Path get() = temp.resolve("materialized")
    private lateinit var cataloguePath: Path

    private val deployDefinition = ReusableEnvironment(
        name = "java-deploy",
        revision = "2026-01",
        tools = listOf(ToolRequirement("probe", "1")),
        variables = EnvironmentSpec(mapOf("TARGET" to "staging")),
        credentials = listOf(
            StringBindingSpec(CredentialsId("deploy-key"), "DEPLOY_KEY"),
            FileBindingSpec(CredentialsId("keystore"), "KEYSTORE_FILE"),
        ),
    )

    @BeforeEach
    fun material() {
        installProbe()
        cataloguePath = temp.resolve("environments.json")
        Files.writeString(
            cataloguePath,
            """
            {"schema":1,"environments":[
              {"name":"java-deploy","revision":"2026-01",
               "tools":[{"name":"probe","version":"1"}],
               "variables":{"TARGET":"staging"},
               "credentials":[
                 {"kind":"string","credentialsId":"deploy-key","variable":"DEPLOY_KEY"},
                 {"kind":"file","credentialsId":"keystore","variable":"KEYSTORE_FILE"}]},
              {"name":"inner-plain","revision":"1","variables":{"TARGET":"inner"}},
              {"name":"broken-env","revision":"1",
               "tools":[{"name":"probe","version":"1"}],
               "variables":{"TARGET":"broken"},
               "credentials":[
                 {"kind":"string","credentialsId":"deploy-key","variable":"DEPLOY_KEY"},
                 {"kind":"string","credentialsId":"missing-key","variable":"MISSING_KEY"}]}
            ]}
            """.trimIndent(),
        )
        Files.createDirectories(materializedDir)
    }

    private fun installProbe() {
        val installation = toolsRoot.resolve("probe").resolve("1")
        val bin = Files.createDirectories(installation.resolve("bin"))
        val executable = bin.resolve("probe")
        Files.writeString(executable, "#!/bin/sh\necho probe-1\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.writeString(
            installation.resolve("tool.json"),
            """{"name":"probe","version":"1","digest":"sha256:probe-1","binDirs":["bin"],"exports":{"PROBE_HOME":"."}}""",
        )
    }

    @Test
    fun `a pinned environment activates tool, variables and text and file credentials, then restores the parent`() {
        val sink = RecordingEventSink()
        val coordinator = coordinator(sink, fullCredentials())
        val plan = plan(
            steps = listOf(
                environmentBlock(
                    id = "step-0",
                    reference = deployDefinition.pinnedReference(),
                    body = listOf(
                        sh("step-0-0", "probe > '${marker("inside-tool.txt")}'"),
                        sh("step-0-1", """printf %s "${'$'}TARGET" > '${marker("inside-target.txt")}'"""),
                        sh("step-0-2", """printf %s "${'$'}DEPLOY_KEY" > '${marker("inside-secret.txt")}'"""),
                        sh("step-0-3", """printf %s "${'$'}KEYSTORE_FILE" > '${marker("inside-key-path.txt")}'"""),
                        sh("step-0-4", """cat "${'$'}KEYSTORE_FILE" > '${marker("inside-key-content.txt")}'"""),
                        environmentBlock(
                            id = "step-0-5",
                            reference = EnvironmentReference("inner-plain", revision = "1"),
                            body = listOf(
                                sh("step-0-5-0", """printf %s "${'$'}TARGET" > '${marker("nested-target.txt")}'"""),
                            ),
                        ),
                        sh("step-0-6", """printf %s "${'$'}TARGET" > '${marker("after-nested-target.txt")}'"""),
                    ),
                ),
                sh("step-1", """printf %s "${'$'}TARGET" > '${marker("outside-target.txt")}'"""),
                sh("step-2", """printf %s "${'$'}{PROBE_HOME:-unset}" > '${marker("outside-probe-home.txt")}'"""),
                sh("step-3", """printf %s "${'$'}{DEPLOY_KEY:-unset}" > '${marker("outside-secret-var.txt")}'"""),
                sh("step-4", """printf %s "${'$'}{KEYSTORE_FILE:-unset}" > '${marker("outside-key-var.txt")}'"""),
            ),
        )

        val outcome = runBlocking { coordinator.run(plan, RunId(RUN_ID)) }

        assertEquals(RunOutcome.Success, outcome, "the run with the activated environment did not succeed")
        assertEquals("probe-1", readMarker("inside-tool.txt"), "the tool resolves by name inside the scope")
        assertEquals("staging", readMarker("inside-target.txt"), "the plain variable shadows the stage's own")
        assertEquals(DEPLOY_SECRET, readMarker("inside-secret.txt"), "the text credential reaches the process")
        assertEquals("keystore-content", readMarker("inside-key-content.txt"), "the file credential reaches the process")
        assertEquals("inner", readMarker("nested-target.txt"), "the nested activation shadows the outer one")
        assertEquals("staging", readMarker("after-nested-target.txt"), "the outer activation is restored after the nested one")
        assertEquals("outer", readMarker("outside-target.txt"), "the stage variable is restored after the scope")
        assertEquals("unset", readMarker("outside-probe-home.txt"), "the tool export does not leak out of the scope")
        assertEquals("unset", readMarker("outside-secret-var.txt"), "the text credential does not leak out of the scope")
        assertEquals("unset", readMarker("outside-key-var.txt"), "the file credential does not leak out of the scope")
        val keyPath = Path.of(readMarker("inside-key-path.txt"))
        assertFalse(Files.exists(keyPath), "the materialized credential file is released when the scope ends: $keyPath")
        assertFalse(
            sink.events.any { it.toString().contains(DEPLOY_SECRET) || it.toString().contains("keystore-content") },
            "no event of the run carries a credential value",
        )
        assertFalse(plan.toString().contains(DEPLOY_SECRET), "the plan carries no credential value")
    }

    @Test
    fun `a credential that cannot be acquired refuses the scope before any child runs and leaves nothing behind`() {
        val sink = RecordingEventSink()
        val coordinator = coordinator(sink, fullCredentials())
        val insideMarker = marker("broken-inside.txt")
        val afterMarker = marker("broken-after.txt")
        val plan = plan(
            steps = listOf(
                environmentBlock(
                    id = "step-0",
                    reference = EnvironmentReference("broken-env", revision = "1"),
                    body = listOf(sh("step-0-0", "probe > '$insideMarker'")),
                ),
                sh("step-1", "probe > '$afterMarker'"),
            ),
        )

        val outcome = runBlocking { coordinator.run(plan, RunId(RUN_ID)) }

        assertTrue(outcome is RunOutcome.Failure, "the run failed: $outcome")
        assertFalse(Files.exists(Path.of(insideMarker)), "no step of a refused scope may run")
        assertFalse(Files.exists(Path.of(afterMarker)), "no step after a failed activation may run")
        val failure = sink.events.filterIsInstance<StepFailed>().firstOrNull()
        assertTrue(
            failure != null && failure.message.contains("missing-key"),
            "the refusal names the credential that could not be acquired: ${sink.events}",
        )
        val leftovers = Files.list(materializedDir).use { stream -> stream.toList() }
        assertEquals(emptyList<Path>(), leftovers, "no materialized credential file survives the refused scope")
        assertFalse(
            sink.events.any { it.toString().contains(DEPLOY_SECRET) },
            "no event of the refused run carries a credential value",
        )
    }

    @Test
    fun `a lock that does not match the published definition refuses the scope by name`() {
        val sink = RecordingEventSink()
        val coordinator = coordinator(sink, fullCredentials())
        val insideMarker = marker("locked-inside.txt")
        val forged = deployDefinition.pinnedReference().copy(lock = Digest("sha256:not-the-lock"))
        val plan = plan(
            steps = listOf(
                environmentBlock(
                    id = "step-0",
                    reference = forged,
                    body = listOf(sh("step-0-0", "probe > '$insideMarker'")),
                ),
            ),
        )

        val outcome = runBlocking { coordinator.run(plan, RunId(RUN_ID)) }

        assertTrue(outcome is RunOutcome.Failure, "the run failed: $outcome")
        assertFalse(Files.exists(Path.of(insideMarker)), "no step of a refused scope may run")
        val failure = sink.events.filterIsInstance<StepFailed>().firstOrNull()
        assertTrue(
            failure != null && failure.message.contains("lock") && failure.message.contains("java-deploy"),
            "the refusal names the environment and its lock: ${sink.events}",
        )
    }

    private fun fullCredentials(): Map<CredentialsId, Credential> = mapOf(
        CredentialsId("deploy-key") to SecretText(
            CredentialsId("deploy-key"),
            bytes = DEPLOY_SECRET.toByteArray(Charsets.UTF_8),
        ),
        CredentialsId("keystore") to SecretFile(
            CredentialsId("keystore"),
            bytes = "keystore-content".toByteArray(Charsets.UTF_8),
            originalName = "keystore.p12",
        ),
    )

    /** The coordinator, composed the way the product composes it, over the local sources. */
    private fun coordinator(sink: RecordingEventSink, credentials: Map<CredentialsId, Credential>): DurableRunCoordinator {
        val executor = WithCredentialsExecutor(
            provider = FakeCredentialProvider(credentials),
            materialization = FakeMaterialization(materializedDir),
            clock = FixedClock,
        )
        return DurableRunCoordinator(
            state = RunState(
                journal = InMemoryOperationJournal(FixedClock),
                cursorStore = InMemoryReplayCursorStore(FixedClock),
                eventSink = sink,
                outputWakeups = null,
                sagaBinding = SagaCompensationBinding(InMemorySagaObligationStore(), LEASE_EPOCH),
            ),
            policy = RunPolicy(
                clock = FixedClock,
                idGenerator = SequentialIdGenerator(),
                effectReplayPolicy = DefaultEffectReplayPolicy(),
                controlDirRoot = controlRoot,
                sandboxProfile = SandboxProfile.NONE,
                workspace = RuntimeWorkspaceTransport(base = null, ownership = WorkspaceOwnership.PIPELINEK),
                credentialProvider = null,
                withCredentialsExecutor = null,
                allowNetwork = false,
                secretPatternRegistry = SecretPatternRegistry(),
            ),
            composition = PluginComposition.resolve(pluginClassLoader = null),
            credentialScopePort = WithCredentialsExecutorScopeAdapter(executor, sink),
            divergenceDetector = StrictFingerprintDivergenceDetector(),
            gateContext = { GateContext.EMPTY },
            retryControlJournal = null,
            waitUntilControlJournal = null,
            scriptedStageExecution = null,
            telemetry = NoopPipelineTelemetry,
            toolProvider = LocalToolProvider(toolsRoot),
            environmentProvider = dev.rubentxu.pipeline.v2.runtime.durable.environment.LocalEnvironmentProvider(
                cataloguePath,
            ),
        )
    }

    private fun plan(steps: List<StepNode>) = CompiledPipeline(
        id = DefinitionId("definition-1"),
        source = SourceDescriptor("environments.pipeline.kts", Digest("digest-1")),
        stages = listOf(
            StageNode(
                id = StageId("stage-0"),
                name = STAGE_NAME,
                environment = EnvironmentSpec(mapOf("TARGET" to "outer")),
                body = StageBody.Steps(steps),
            ),
        ),
        pluginLockDigest = Digest("digest-1"),
    )

    private fun environmentBlock(id: String, reference: EnvironmentReference, body: List<StepNode>) = BlockStepNode(
        id = StepId(id),
        pluginStepId = PluginStepId("core.withEnvironment"),
        payload = VersionedStepPayload(
            SCHEMA_VERSION,
            buildJsonObject {
                put("kind", "withEnvironment")
                put("name", reference.name)
                reference.revision?.let { put("revision", it) }
                reference.lock?.let { put("lock", it.value) }
            }.toString(),
        ),
        body = body,
    )

    private fun sh(id: String, command: String) = OpaqueStepNode(
        id = StepId(id),
        pluginStepId = PluginStepId("core.sh"),
        payload = VersionedStepPayload(
            SCHEMA_VERSION,
            buildJsonObject {
                put("kind", "sh")
                put("command", command)
                put("isScriptBlock", false)
                put("returnStdout", false)
            }.toString(),
        ),
    )

    private fun marker(name: String): String {
        val path = temp.resolve("markers").resolve(name)
        Files.createDirectories(path.parent)
        return path.toAbsolutePath().normalize().toString()
    }

    private fun readMarker(name: String): String =
        Files.readString(Path.of(marker(name))).trim()

    /** The store edge: answers with the credentials the row owns, by identifier. */
    private class FakeCredentialProvider(
        private val credentials: Map<CredentialsId, Credential>,
    ) : CredentialProvider {
        override val providerId: String = "test"

        override fun resolve(id: CredentialsId): SecretHandle {
            val credential = credentials[id]
                ?: throw IllegalArgumentException("credential '${id.value}' is not present")
            val bytes = when (credential) {
                is SecretText -> credential.bytes
                is SecretFile -> credential.bytes
                else -> throw IllegalArgumentException("credential '${id.value}' has no text form")
            }
            return SecretHandle.secret(bytes)
        }

        override fun resolveToCredential(id: CredentialsId): Credential =
            credentials[id] ?: throw IllegalArgumentException("credential '${id.value}' is not present")

        override fun close() = Unit
    }

    /** Writes each file credential under the directory the row owns, at owner-only permissions. */
    private class FakeMaterialization(private val directory: Path) : CredentialMaterialization {
        override fun materialize(credential: Credential, kind: MaterializationKind): MaterializedCredential {
            val file = credential as? SecretFile
                ?: throw IllegalArgumentException("only a file credential materializes to a file")
            Files.createDirectories(directory)
            val path = directory.resolve(file.originalName ?: "credential")
            Files.write(path, file.bytes)
            runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")) }
            return MaterializedCredential.fromPath(credential.id, kind, path)
        }

        override fun close() = Unit
    }

    private class RecordingEventSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(FIXED_MILLIS)
    }

    private companion object {
        const val STAGE_NAME = "build"
        const val RUN_ID = "run-1"
        const val LEASE_EPOCH = 1L
        const val SCHEMA_VERSION = "dsl-v1"
        const val FIXED_MILLIS = 1_700_000_000_000L
        const val DEPLOY_SECRET = "deploy-secret-value"
    }
}
