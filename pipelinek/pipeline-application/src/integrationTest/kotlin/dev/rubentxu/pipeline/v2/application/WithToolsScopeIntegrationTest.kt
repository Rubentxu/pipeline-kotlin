package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.RunOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.DefaultEffectReplayPolicy
import dev.rubentxu.pipeline.v2.domain.durable.StrictFingerprintDivergenceDetector
import dev.rubentxu.pipeline.v2.domain.directive.GateContext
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
import dev.rubentxu.pipeline.v2.runtime.durable.LocalToolProvider
import dev.rubentxu.pipeline.v2.runtime.durable.SagaCompensationBinding
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeFailure
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeOutcome
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopePort
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.SandboxProfile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

/**
 * The `withTools` scope, run for real.
 *
 * ## The guarantee under trial
 *
 * That a requirement declared by name and version activates the release
 * previously installed on this machine: inside the scope the tool resolves
 * by name and carries its exports, outside it neither is there, and two
 * parallel branches that ask for different versions each run with their
 * own. A tool that is not installed refuses the scope before its body
 * runs, naming the tool.
 *
 * ## Why this is an integration row
 *
 * Because the claim crosses every seam the feature owns: the DSL declares
 * the requirement, the compiler carries it without a path, the local
 * provider verifies it against the installation, and the shell launches
 * with the composed environment. Only a run that reaches a real process
 * says all of them agree.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class WithToolsScopeIntegrationTest {

    @TempDir
    lateinit var temp: Path

    private val toolsRoot: Path get() = temp.resolve("tools")

    @BeforeEach
    fun installTools() {
        installProbe("1")
        installProbe("2")
    }

    private fun installProbe(version: String) {
        val installation = toolsRoot.resolve("probe").resolve(version)
        val bin = Files.createDirectories(installation.resolve("bin"))
        val executable = bin.resolve("probe")
        Files.writeString(executable, "#!/bin/sh\necho probe-$version\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.writeString(
            installation.resolve("tool.json"),
            """{"name":"probe","version":"$version","digest":"sha256:probe-$version","binDirs":["bin"],"exports":{"PROBE_HOME":"."}}""",
        )
    }

    @Test
    fun `a previously installed tool runs by name inside the scope and the parent is restored`() {
        val insideMarker = temp.resolve("inside.txt")
        val outsideMarker = temp.resolve("outside.txt")
        // A competing probe on the parent PATH: only a composition that puts
        // the tool directories first resolves the activated release here.
        val shimBin = Files.createDirectories(temp.resolve("shim"))
        val shim = shimBin.resolve("probe")
        Files.writeString(shim, "#!/bin/sh\necho probe-parent\n")
        Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rwxr-xr-x"))
        val spec = pipeline {
            stages {
                stage("build") {
                    environment { env("PATH", "$shimBin:/bin:/usr/bin") }
                    withTools(ToolRequirement("probe", "1")) {
                        sh("probe > '$insideMarker'")
                        sh("echo \$PROBE_HOME >> '$insideMarker'")
                    }
                    sh("echo \${PROBE_HOME:-none} > '$outsideMarker'")
                    sh("echo \$PATH >> '$outsideMarker'")
                }
            }
        }

        val outcome = runBlocking { coordinator(RecordingEventSink()).run(compile(spec), RunId("run-1")) }

        assertEquals(RunOutcome.Success, outcome, "the run with the activated tool did not succeed")
        assertEquals(
            listOf(
                "probe-1",
                toolsRoot.resolve("probe").resolve("1").toAbsolutePath().normalize().toString(),
            ),
            Files.readAllLines(insideMarker),
            "inside the scope the tool resolves by name and exports its home",
        )
        val outside = Files.readAllLines(outsideMarker)
        assertEquals("none", outside[0], "the export does not leak out of the scope")
        assertFalse(
            outside[1].contains(toolsRoot.toString()),
            "the parent PATH keeps no tool directory after the scope: ${outside[1]}",
        )
    }

    @Test
    fun `parallel branches activate different versions without contaminating each other`() {
        val markerA = temp.resolve("branch-a.txt")
        val markerB = temp.resolve("branch-b.txt")
        val spec = pipeline {
            stages {
                stage("fan") {
                    parallel {
                        branch("a") {
                            withTools(ToolRequirement("probe", "1")) {
                                sh("probe > '$markerA'")
                            }
                        }
                        branch("b") {
                            withTools(ToolRequirement("probe", "2")) {
                                sh("probe > '$markerB'")
                            }
                        }
                    }
                }
            }
        }

        val outcome = runBlocking { coordinator(RecordingEventSink()).run(compile(spec), RunId("run-2")) }

        assertEquals(RunOutcome.Success, outcome, "the fan with two tool versions did not succeed")
        assertEquals(listOf("probe-1"), Files.readAllLines(markerA), "branch a ran version 1")
        assertEquals(listOf("probe-2"), Files.readAllLines(markerB), "branch b ran version 2")
    }

    @Test
    fun `an absent tool refuses the scope by name and its body never runs`() {
        val marker = temp.resolve("never.txt")
        val sink = RecordingEventSink()
        val spec = pipeline {
            stages {
                stage("build") {
                    withTools(ToolRequirement("probe", "9")) {
                        sh("probe > '$marker'")
                    }
                }
            }
        }

        val outcome = runBlocking { coordinator(sink).run(compile(spec), RunId("run-3")) }

        assertTrue(outcome is RunOutcome.Failure, "the run failed: $outcome")
        assertFalse(Files.exists(marker), "no step of a refused scope may run")
        val failure = sink.events.filterIsInstance<StepFailed>().singleOrNull()
        assertTrue(
            failure != null && failure.message.contains("probe") && failure.message.contains("9"),
            "the refusal names the tool and the version asked for: ${sink.events}",
        )
    }

    private fun compile(
        spec: dev.rubentxu.pipeline.v2.dsl.PipelineSpec,
    ) = DslCompiledPipelineCompiler.compile(
        spec = spec,
        sourcePath = "pipeline.kts",
        sourceContent = "pipeline { }",
        pluginLockDigest = Digest("lock"),
    )

    /** The coordinator, composed the way the product composes it, over the local tools. */
    private fun coordinator(sink: EventSink): DurableRunCoordinator = DurableRunCoordinator(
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
        toolProvider = LocalToolProvider(toolsRoot),
    )

    @TempDir
    lateinit var controlRoot: Path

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
