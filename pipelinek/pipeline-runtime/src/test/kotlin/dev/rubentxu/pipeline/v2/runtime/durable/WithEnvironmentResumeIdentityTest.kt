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
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.directive.GateContext
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DefaultEffectReplayPolicy
import dev.rubentxu.pipeline.v2.domain.durable.StrictFingerprintDivergenceDetector
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentProvider
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import dev.rubentxu.pipeline.v2.domain.environment.checkAgainst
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
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

/**
 * The effective identity of a `withEnvironment` scope, across a resume.
 *
 * ## The guarantee under trial
 *
 * A scope entered under an unpinned reference — a name only — is identified
 * before its body runs: the first entry journals the pinned identity it
 * resolved, and a later entry of the same run resolves that identity instead
 * of asking the catalogue again. After the catalogue moves to a new
 * revision the resumed body still runs under the first definition; when the
 * pinned definition can no longer be answered, or a credential can no
 * longer be acquired, the resume refuses by name before any child runs.
 * Completed children are never repeated, and no journal row or event ever
 * carries a credential value.
 *
 * ## Why this instrument
 *
 * The pause is real: the second child is gated on a file the first run does
 * not create, so the first run stops with the first child journaled and the
 * second unrun. The resume is a new coordinator over the same journal, the
 * synthesis of a restarted process, and the catalogue between the two runs
 * is a provider the row owns.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class WithEnvironmentResumeIdentityTest {

    @TempDir
    lateinit var temp: Path

    @TempDir
    lateinit var controlRoot: Path

    private val materializedDir: Path get() = temp.resolve("materialized")

    private val revisionOne = ReusableEnvironment(
        name = ENVIRONMENT_NAME,
        revision = "1",
        variables = EnvironmentSpec(mapOf("TARGET" to "staging")),
        credentials = listOf(StringBindingSpec(CredentialsId("deploy-key"), "DEPLOY_KEY")),
    )

    private val revisionTwo = ReusableEnvironment(
        name = ENVIRONMENT_NAME,
        revision = "2",
        variables = EnvironmentSpec(mapOf("TARGET" to "production")),
        credentials = listOf(StringBindingSpec(CredentialsId("deploy-key"), "DEPLOY_KEY")),
    )

    @BeforeEach
    fun material() {
        Files.createDirectories(materializedDir)
        Files.createDirectories(temp.resolve("tools"))
        Files.createDirectories(temp.resolve("markers"))
    }

    @Test
    fun `a resume continues under the pinned revision after the catalogue moved`() {
        val journal = InMemoryOperationJournal(FixedClock)
        val provider = SyntheticEnvironmentProvider()
        provider.publish(revisionOne)
        val credentials = CountingCredentialProvider(fullCredentials())
        val firstSink = RecordingEventSink()
        val plan = plan()

        val first = runBlocking { coordinator(journal, firstSink, provider, credentials).run(plan, RunId(RUN_ID)) }

        assertTrue(first is RunOutcome.Failure, "the gated first run stopped at the second child: $first")
        assertEquals(listOf("staging"), linesOf("target-one.txt"), "the first child ran under revision 1")
        assertFalse(Files.exists(Path.of(marker("target-two.txt"))), "the gated child did not run yet")
        val resolutionsAfterFirstRun = credentials.resolveCount

        provider.publish(revisionTwo)
        Files.writeString(Path.of(marker("gate.txt")), "open")
        val secondSink = RecordingEventSink()
        val second = runBlocking { coordinator(journal, secondSink, provider, credentials).run(plan, RunId(RUN_ID)) }

        assertEquals(RunOutcome.Success, second, "the resume under the pinned revision did not succeed")
        assertEquals(
            listOf("staging"),
            linesOf("target-one.txt"),
            "the completed child was not repeated by the resume",
        )
        assertEquals(
            listOf("staging"),
            linesOf("target-two.txt"),
            "the resumed child runs under revision 1, not under the catalogue's new revision 2",
        )
        assertEquals(
            listOf(DEPLOY_SECRET),
            linesOf("secret-two.txt"),
            "the resumed child received a freshly acquired credential",
        )
        assertTrue(
            credentials.resolveCount > resolutionsAfterFirstRun,
            "the credential was acquired again at re-entry instead of replayed",
        )
        assertEquals(
            revisionOne.pinnedReference(),
            provider.seenReferences.lastOrNull(),
            "the resume resolved the pinned identity, not the declared name-only reference",
        )
        val pin = journal.get(PIN_OPERATION_ID, 1)
        assertNotNull(pin, "the first entry journaled the effective identity")
        val params = pin!!.input.params
        assertEquals(ENVIRONMENT_NAME, params["environmentName"]?.toString()?.trim('"'), "the pin names the environment")
        assertEquals("1", params["revision"]?.toString()?.trim('"'), "the pin records revision 1")
        assertEquals(
            revisionOne.lockDigest().value,
            params["lock"]?.toString()?.trim('"'),
            "the pin records the lock of revision 1",
        )
        assertNoSecretAnywhere(journal, firstSink, secondSink)
    }

    @Test
    fun `a resume whose pinned revision was withdrawn refuses by name and repeats nothing`() {
        val journal = InMemoryOperationJournal(FixedClock)
        val provider = SyntheticEnvironmentProvider()
        provider.publish(revisionOne)
        val credentials = CountingCredentialProvider(fullCredentials())
        val firstSink = RecordingEventSink()
        val plan = plan()

        val first = runBlocking { coordinator(journal, firstSink, provider, credentials).run(plan, RunId(RUN_ID)) }
        assertTrue(first is RunOutcome.Failure, "the gated first run stopped at the second child: $first")
        val resolutionsAfterFirstRun = credentials.resolveCount

        provider.withdraw("1")
        Files.writeString(Path.of(marker("gate.txt")), "open")
        val secondSink = RecordingEventSink()
        val second = runBlocking { coordinator(journal, secondSink, provider, credentials).run(plan, RunId(RUN_ID)) }

        assertTrue(second is RunOutcome.Failure, "the resume refused explicitly instead of continuing: $second")
        assertEquals(listOf("staging"), linesOf("target-one.txt"), "the completed child effect stands once")
        assertFalse(
            Files.exists(Path.of(marker("target-two.txt"))),
            "no child ran under an environment the catalogue no longer answers",
        )
        assertEquals(
            resolutionsAfterFirstRun,
            credentials.resolveCount,
            "the refusal happened before any credential was acquired",
        )
        val failure = secondSink.events.filterIsInstance<StepFailed>().firstOrNull()
        assertTrue(
            failure != null && failure.message.contains(ENVIRONMENT_NAME) && failure.message.contains("revision"),
            "the refusal names the environment and its pinned revision: ${secondSink.events}",
        )
        assertNoSecretAnywhere(journal, firstSink, secondSink)
    }

    @Test
    fun `a resume whose credential was revoked refuses before any child runs`() {
        val journal = InMemoryOperationJournal(FixedClock)
        val provider = SyntheticEnvironmentProvider()
        provider.publish(revisionOne)
        val firstSink = RecordingEventSink()
        val plan = plan()

        val first = runBlocking {
            coordinator(journal, firstSink, provider, CountingCredentialProvider(fullCredentials()))
                .run(plan, RunId(RUN_ID))
        }
        assertTrue(first is RunOutcome.Failure, "the gated first run stopped at the second child: $first")

        Files.writeString(Path.of(marker("gate.txt")), "open")
        val secondSink = RecordingEventSink()
        val revokedCredentials = CountingCredentialProvider(emptyMap())
        val second = runBlocking {
            coordinator(journal, secondSink, provider, revokedCredentials).run(plan, RunId(RUN_ID))
        }

        assertTrue(second is RunOutcome.Failure, "the resume refused instead of running without its credential: $second")
        assertEquals(listOf("staging"), linesOf("target-one.txt"), "the completed child effect stands once")
        assertFalse(
            Files.exists(Path.of(marker("target-two.txt"))),
            "no child ran while the credential could not be re-acquired",
        )
        val failure = secondSink.events.filterIsInstance<StepFailed>().firstOrNull()
        assertTrue(
            failure != null && failure.message.contains("deploy-key"),
            "the refusal names the credential that could not be acquired: ${secondSink.events}",
        )
        assertNoSecretAnywhere(journal, firstSink, secondSink)
    }

    private fun fullCredentials(): Map<CredentialsId, Credential> = mapOf(
        CredentialsId("deploy-key") to SecretText(
            CredentialsId("deploy-key"),
            bytes = DEPLOY_SECRET.toByteArray(Charsets.UTF_8),
        ),
    )

    /** The coordinator, composed the way the product composes it; the journal is the one shared fact. */
    private fun coordinator(
        journal: InMemoryOperationJournal,
        sink: RecordingEventSink,
        environmentProvider: SyntheticEnvironmentProvider,
        credentials: CountingCredentialProvider,
    ): DurableRunCoordinator {
        val executor = WithCredentialsExecutor(
            provider = credentials,
            materialization = NoFileMaterialization,
            clock = FixedClock,
        )
        return DurableRunCoordinator(
            state = RunState(
                journal = journal,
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
            toolProvider = LocalToolProvider(temp.resolve("tools")),
            environmentProvider = environmentProvider,
        )
    }

    /** One stage, one name-only environment scope, two children: the first completes, the second is gated. */
    private fun plan(): CompiledPipeline {
        val targetOne = marker("target-one.txt")
        val secretOne = marker("secret-one.txt")
        val targetTwo = marker("target-two.txt")
        val secretTwo = marker("secret-two.txt")
        val gate = marker("gate.txt")
        val steps = listOf(
            BlockStepNode(
                id = StepId("step-0"),
                pluginStepId = PluginStepId("core.withEnvironment"),
                payload = VersionedStepPayload(
                    SCHEMA_VERSION,
                    buildJsonObject {
                        put("kind", "withEnvironment")
                        put("name", ENVIRONMENT_NAME)
                    }.toString(),
                ),
                body = listOf(
                    sh(
                        "step-0-0",
                        """printf '%s\n' "${'$'}TARGET" >> '$targetOne' && printf '%s\n' "${'$'}DEPLOY_KEY" >> '$secretOne'""",
                    ),
                    sh(
                        "step-0-1",
                        """test -f '$gate' && printf '%s\n' "${'$'}TARGET" >> '$targetTwo' && printf '%s\n' "${'$'}DEPLOY_KEY" >> '$secretTwo'""",
                    ),
                ),
            ),
        )
        return CompiledPipeline(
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
    }

    private fun sh(id: String, command: String): StepNode = OpaqueStepNode(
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

    private fun marker(name: String): String =
        temp.resolve("markers").resolve(name).toAbsolutePath().normalize().toString()

    private fun linesOf(name: String): List<String> {
        val path = Path.of(marker(name))
        return if (Files.exists(path)) Files.readAllLines(path) else emptyList()
    }

    private fun assertNoSecretAnywhere(journal: InMemoryOperationJournal, vararg sinks: RecordingEventSink) {
        val journalText = journal.listForRun(RUN_ID).joinToString("\n") { it.toString() } +
            (journal.get(PIN_OPERATION_ID, 1)?.toString().orEmpty())
        assertFalse(journalText.contains(DEPLOY_SECRET), "no journal row carries a credential value")
        assertFalse(
            sinks.any { sink -> sink.events.any { it.toString().contains(DEPLOY_SECRET) } },
            "no event carries a credential value",
        )
    }

    /** A catalogue the row owns: revisions are retained until withdrawn, and the latest answers an unpinned name. */
    private class SyntheticEnvironmentProvider : EnvironmentProvider {
        private val byRevision = LinkedHashMap<String, ReusableEnvironment>()
        private var latest: ReusableEnvironment? = null

        val seenReferences = mutableListOf<EnvironmentReference>()

        fun publish(definition: ReusableEnvironment) {
            byRevision[definition.revision] = definition
            latest = definition
        }

        fun withdraw(revision: String) {
            byRevision.remove(revision)
            if (latest?.revision == revision) latest = byRevision.values.lastOrNull()
        }

        override fun resolve(reference: EnvironmentReference): EnvironmentResolution {
            seenReferences.add(reference)
            val target = reference.revision?.let { byRevision[it] }
                ?: latest
                ?: byRevision.values.firstOrNull()
                ?: return EnvironmentResolution.Refused(EnvironmentRefusal.NotFound(reference))
            val refusal = reference.checkAgainst(target)
            return if (refusal == null) {
                EnvironmentResolution.Resolved(target)
            } else {
                EnvironmentResolution.Refused(refusal)
            }
        }
    }

    /** The store edge, counting every acquisition so a re-entry can be seen to acquire again. */
    private class CountingCredentialProvider(
        private val credentials: Map<CredentialsId, Credential>,
    ) : CredentialProvider {
        override val providerId: String = "test"

        var resolveCount = 0
            private set

        override fun resolve(id: CredentialsId): SecretHandle {
            resolveCount += 1
            val credential = credentials[id]
                ?: throw IllegalArgumentException("credential '${id.value}' is not present")
            val bytes = (credential as? SecretText)?.bytes
                ?: throw IllegalArgumentException("credential '${id.value}' has no text form")
            return SecretHandle.secret(bytes)
        }

        override fun resolveToCredential(id: CredentialsId): Credential {
            resolveCount += 1
            return credentials[id] ?: throw IllegalArgumentException("credential '${id.value}' is not present")
        }

        override fun close() = Unit
    }

    /** No file credential is bound in this row, so no materialization can be asked for. */
    private object NoFileMaterialization : CredentialMaterialization {
        override fun materialize(credential: Credential, kind: MaterializationKind): MaterializedCredential =
            throw IllegalArgumentException("no file credential is bound in this row")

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
        const val ENVIRONMENT_NAME = "java-deploy"
        const val STAGE_NAME = "build"
        const val RUN_ID = "run-1"
        const val LEASE_EPOCH = 1L
        const val SCHEMA_VERSION = "dsl-v1"
        const val FIXED_MILLIS = 1_700_000_000_000L
        const val DEPLOY_SECRET = "deploy-secret-value"
        const val PIN_OPERATION_ID = "run-1-s0-0-environment-pin"
    }
}
