package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.RunOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DefaultEffectReplayPolicy
import dev.rubentxu.pipeline.v2.domain.durable.StrictFingerprintDivergenceDetector
import dev.rubentxu.pipeline.v2.domain.directive.GateContext
import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolRecipe
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceOwnership
import dev.rubentxu.pipeline.v2.dsl.pipeline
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
import dev.rubentxu.pipeline.v2.runtime.durable.DurableRunCoordinator
import dev.rubentxu.pipeline.v2.runtime.durable.SagaCompensationBinding
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeFailure
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeOutcome
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopePort
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.SandboxProfile
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.tooling.ToolingInstaller
import dev.rubentxu.pipeline.v2.tooling.ToolingMode
import dev.rubentxu.pipeline.v2.tooling.ToolingOptions
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

/**
 * A pipeline run whose tool is absent, obtained from an approved catalogue.
 *
 * The guarantee under trial crosses every seam the feature owns: the DSL
 * declares the requirement, the catalogue-driven provider installs the
 * missing release through the configured installer into controlled staging,
 * verifies its content and receipts, publishes it under the local layout,
 * and activates it for the scope; a second run over the same roots reuses
 * the verified content without the installer running again, and an
 * unapproved source refuses the scope before its body runs. The installer
 * is a local fixture honouring the real invocation, so no row depends on
 * the network.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class CataloguedToolInstallationIntegrationTest {

    @TempDir
    lateinit var temp: Path

    @TempDir
    lateinit var controlRoot: Path

    private val toolsRoot: Path get() = temp.resolve("tools")
    private val counter: Path get() = temp.resolve("installs.log")

    private fun writeInstaller(): Path {
        val script = temp.resolve("fixture-installer.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "2099.1.0 fixture"; exit 0; fi
            spec="${'$'}2"
            target="${'$'}3"
            echo install >> "$counter"
            version=${'$'}(printf %s "${'$'}spec" | sed 's/.*@//')
            mkdir -p "${'$'}target/bin"
            printf '#!/bin/sh\necho probe-%s\n' "${'$'}version" > "${'$'}target/bin/probe"
            chmod +x "${'$'}target/bin/probe"
            """.trimIndent(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        return script
    }

    private fun catalogue(allowedSources: List<String>): ToolCatalogue = ToolCatalogue(
        recipes = listOf(
            ToolRecipe(
                name = "probe",
                version = "1",
                platform = ToolPlatform.current(),
                backend = "fixture",
                toolSpec = "fixture:probe@1",
                source = "fixture://approved/probe/1",
                binDirs = listOf("bin"),
                exports = mapOf("PROBE_HOME" to "."),
                executables = listOf("bin/probe"),
            ),
        ),
        allowedBackends = listOf("fixture"),
        allowedSources = allowedSources,
    )

    private fun provider(script: Path, allowedSources: List<String>): ToolProvider = ToolingInstaller.create(
        ToolingOptions(
            root = toolsRoot,
            mode = ToolingMode.INSTALL,
            catalogue = catalogue(allowedSources),
            lockFile = temp.resolve("tool-lock.json"),
            installerCommand = listOf(script.toString()),
            platform = ToolPlatform.current(),
            cancelled = { false },
        ),
    )

    private fun installCount(): Int =
        if (Files.exists(counter)) Files.readAllLines(counter).size else 0

    private fun probePipeline(marker: Path, exportMarker: Path) = pipeline {
        stages {
            stage("build") {
                withTools(ToolRequirement("probe", "1")) {
                    sh("probe > '$marker'")
                    sh("echo \$PROBE_HOME >> '$exportMarker'")
                }
            }
        }
    }

    @Test
    fun `a missing tool is installed activated and reused by a second run`() {
        val script = writeInstaller()
        val firstMarker = temp.resolve("first.txt")
        val firstExport = temp.resolve("first-export.txt")

        val first = runBlocking {
            coordinator(RecordingEventSink(), provider(script, listOf("fixture://approved/")))
                .run(compile(probePipeline(firstMarker, firstExport)), RunId("run-1"))
        }

        assertEquals(RunOutcome.Success, first, "the run that installed the tool did not succeed")
        assertEquals(listOf("probe-1"), Files.readAllLines(firstMarker))
        assertEquals(
            listOf(toolsRoot.resolve("probe").resolve("1").toAbsolutePath().normalize().toString()),
            Files.readAllLines(firstExport),
        )
        assertEquals(1, installCount())

        val secondMarker = temp.resolve("second.txt")
        val secondExport = temp.resolve("second-export.txt")
        val second = runBlocking {
            coordinator(RecordingEventSink(), provider(script, listOf("fixture://approved/")))
                .run(compile(probePipeline(secondMarker, secondExport)), RunId("run-2"))
        }

        assertEquals(RunOutcome.Success, second, "the run that reused the tool did not succeed")
        assertEquals(listOf("probe-1"), Files.readAllLines(secondMarker))
        assertEquals(1, installCount(), "the second run must reuse the verified content, not reinstall it")
    }

    @Test
    fun `an unapproved source refuses the scope and the installer never runs`() {
        val script = writeInstaller()
        val marker = temp.resolve("never.txt")
        val exportMarker = temp.resolve("never-export.txt")
        val sink = RecordingEventSink()

        val outcome = runBlocking {
            coordinator(sink, provider(script, allowedSources = emptyList()))
                .run(compile(probePipeline(marker, exportMarker)), RunId("run-3"))
        }

        assertTrue(outcome is RunOutcome.Failure, "the run with an unapproved source succeeded: $outcome")
        assertFalse(Files.exists(marker), "no step of a refused scope may run")
        assertEquals(0, installCount())
        val failure = sink.events.filterIsInstance<StepFailed>().singleOrNull()
        assertTrue(
            failure != null && failure.message.contains("probe") &&
                failure.message.contains("not an approved source"),
            "the refusal names the tool and the unapproved source: ${sink.events}",
        )
    }

    private fun compile(spec: dev.rubentxu.pipeline.v2.dsl.PipelineSpec) = DslCompiledPipelineCompiler.compile(
        spec = spec,
        sourcePath = "pipeline.kts",
        sourceContent = "pipeline { }",
        pluginLockDigest = Digest("lock"),
    )

    /** The coordinator, composed the way the product composes it, over the catalogued provider. */
    private fun coordinator(sink: EventSink, toolProvider: ToolProvider): DurableRunCoordinator =
        DurableRunCoordinator(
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
            composition = PluginComposition.resolve(pluginClassLoader = javaClass.classLoader),
            credentialScopePort = CredentialScopePort { _, _ ->
                CredentialScopeOutcome.Unavailable(CredentialScopeFailure.StoreUnavailable("not used"))
            },
            divergenceDetector = StrictFingerprintDivergenceDetector(),
            gateContext = { GateContext.EMPTY },
            retryControlJournal = null,
            waitUntilControlJournal = null,
            scriptedStageExecution = null,
            telemetry = NoopPipelineTelemetry,
            toolProvider = toolProvider,
        )

    private object FixedClock : Clock {
        override fun now(): Instant = Instant.ofEpochMilli(FIXED_MILLIS)
    }

    private class RecordingEventSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    private companion object {
        const val LEASE_EPOCH = 1L
        const val FIXED_MILLIS = 1_700_000_000_000L
    }
}
