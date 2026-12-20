package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionResult
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * How a stash import reaches a run: the option of the command line and the field of the start.
 *
 * - Only the verb that runs accepts `--stash-import`; it repeats, in order, and a blank value
 *   is refused by name.
 * - The service resolves each name inside the directory admitted for workspaces and hands the
 *   child one `--stash-import` per name, in order; a name that leaves the directory or names
 *   nothing is refused by name before any child is launched.
 * - The same key with other stashes is another request, and a start without stashes keeps the
 *   argv it always had.
 */
class StashImportDeliveryTest {

    @Test
    fun `the verb that runs nothing refuses a stash import by naming its owner`() {
        val parsed = CliExecutionParser.parse(arrayOf("validate", "--stash-import", "/tmp/s", "build.kts"))

        val rejected = assertInstanceOf(CliParseResult.Rejected::class.java, parsed)
        val error = assertInstanceOf(CliError.OptionBelongsToVerb::class.java, rejected.error)
        assertEquals("--stash-import", error.option)
        assertEquals("run", error.owner)
    }

    @Test
    fun `the verb that runs carries every stash import in order and a blank one is refused`() {
        val parsed = CliExecutionParser.parse(
            arrayOf("run", "--stash-import", "/tmp/b", "--stash-import", "/tmp/a", "build.kts"),
        )
        val blank = CliExecutionParser.parse(arrayOf("run", "--stash-import", " ", "build.kts"))

        assertEquals(listOf("/tmp/b", "/tmp/a"), assertInstanceOf(CliParseResult.Parsed::class.java, parsed).flags.stashImports)
        val error = assertInstanceOf(CliParseResult.Rejected::class.java, blank).error
        assertEquals(CliError.MissingOptionValue("--stash-import"), error)
    }

    @Test
    fun `admitted names reach the child as one option each, in order, by their real path`(@TempDir root: Path) {
        val workspaces = Files.createDirectories(root.resolve("workspaces"))
        val second = Files.createDirectories(workspaces.resolve("imports/second"))
        val first = Files.createDirectories(workspaces.resolve("imports/first"))
        val port = FakePort()

        val outcome = supervisor(root, workspaces, port).start(request(stashes = listOf("imports/second", "imports/first")))

        val accepted = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, outcome)
        assertEquals(listOf("imports/second", "imports/first"), accepted.stashes, "the answer echoes the names")
        val argv = argvOf(port.requests.single())
        val values = argv.indices.filter { argv[it] == "--stash-import" }.map { argv[it + 1] }
        assertEquals(listOf(second.toRealPath().toString(), first.toRealPath().toString()), values)
    }

    @Test
    fun `a name that leaves the admitted directory or names nothing is refused before any child`(@TempDir root: Path) {
        val workspaces = Files.createDirectories(root.resolve("workspaces"))
        Files.createDirectories(root.resolve("outside"))
        val port = FakePort()
        val supervisor = supervisor(root, workspaces, port)

        for (name in listOf("../outside", "absent", "/etc")) {
            val outcome = supervisor.start(request(stashes = listOf(name)))
            val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome, name)
            assertEquals(ServiceRefusal.WorkspaceNotAdmitted(name), refused.refusal)
        }
        assertTrue(port.requests.isEmpty(), "no child was launched")
    }

    @Test
    fun `the same key with other stashes is a conflict and a start without stashes has no option`(@TempDir root: Path) {
        val workspaces = Files.createDirectories(root.resolve("workspaces"))
        Files.createDirectories(workspaces.resolve("a"))
        Files.createDirectories(workspaces.resolve("b"))
        val port = FakePort()
        val supervisor = supervisor(root, workspaces, port)

        assertInstanceOf(ServiceStartOutcome.Accepted::class.java, supervisor.start(request("key-1", listOf("a"))))
        val second = supervisor.start(request("key-1", listOf("b")))
        assertEquals(ServiceRefusal.IdempotencyConflict("key-1"), assertInstanceOf(ServiceStartOutcome.Refused::class.java, second).refusal)

        supervisor.start(request("key-2"))
        assertFalse(argvOf(port.requests.last()).contains("--stash-import"))
    }

    private fun supervisor(root: Path, workspaces: Path, port: DurableTaskRuntime): ServiceRunSupervisor {
        val scripts = Files.createDirectories(root.resolve("scripts"))
        Files.writeString(scripts.resolve("build.kts"), "print(1)")
        val reading = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))
        val registry = assertInstanceOf(ServiceStartRegistryReading.Read::class.java, reading).registry
        return ServiceRunSupervisor(
            admission = ServiceStartAdmission(scripts, workspaces),
            runPolicy = ServiceRunPolicy(
                eventStore = "/tmp/store.db",
                controlRoot = "/tmp/control",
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
            limits = ServiceStartLimits(maxSupervisedRuns = 4, startDeadlineMillis = 5_000L),
            supervisionRoot = root.resolve("supervisions"),
        )
    }

    private fun request(key: String? = null, stashes: List<String> = emptyList()) = ServiceStartRequest(
        script = "build.kts",
        workspace = null,
        idempotencyKey = key,
        credentialDigest = "digest-of-the-client",
        stashes = stashes,
    )

    private fun argvOf(request: TaskExecutionRequest): List<String> = (request.task as TaskSpec.ExecTask).argv

    /** A child that prints the receipt of its launch, with the correlation it was given. */
    private class FakePort : DurableTaskRuntime {
        val requests = mutableListOf<TaskExecutionRequest>()

        override suspend fun execute(request: TaskExecutionRequest, outputSink: ExecutionOutputSink): TaskExecutionResult {
            synchronized(requests) { requests += request }
            val argv = (request.task as TaskSpec.ExecTask).argv
            val correlation = argv[argv.indexOf("--correlation-id") + 1]
            outputSink.append(
                OutputChunk.stdout(
                    (
                        """{"schema":"pipelinek.launch/1","runId":"run-${requests.size}","correlationId":"$correlation",""" +
                            """"ownerId":"owner-1","startedAtMs":1700,"status":"Launched"}""" + "\n"
                        ).toByteArray(),
                ),
            )
            return TaskExecutionResult(exitCode = 0, startedAtEpochMs = 0L, endedAtEpochMs = 0L)
        }
    }
}
