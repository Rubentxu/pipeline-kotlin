package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.domain.durable.TaskStream
import dev.rubentxu.pipeline.v2.domain.step.RunParameterValues
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.StageStarted
import dev.rubentxu.pipeline.v2.events.durable.EventStoreAdmission
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.admitEventStore
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironment
import dev.rubentxu.pipeline.v2.runtime.ParameterEnvironmentOutcome
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.ProcessDurableTaskRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The declared parameters of a run reach the environment through the command line.
 *
 * ## The guarantee under trial
 *
 * What a run DECLARES is exported to the environment of the run, and both views of the value
 * answer the same thing: the body's `env(name)` and the child process of a `sh` step. The value
 * comes from the carrier of the run — the `--param` of this invocation, the declaration's
 * default, or, in a resumed run, the values the run was STARTED with — and never from the
 * environment of the process that launched the CLI, even when the process defines the same name:
 *
 *  - a `--param` beats a variable of the same name the operator's shell carries;
 *  - the declared default beats it too when the invocation delivers nothing;
 *  - a `--resume` rebuilds its environment from the carrier of the run, so the shell the resumed
 *    invocation runs in cannot rewrite what the run was started with.
 *
 * ## Why this instrument runs the CLI in a child JVM
 *
 * Because the collision under trial is between the run's carrier and the process that HOSTS the
 * CLI: a test that called the compiler in its own JVM could not give the CLI child a `TARGET`
 * of its own without mutating its own process environment.
 *
 * ## What this does not freeze
 *
 * How long a child takes, and the wording around the values and around a refusal: the facts
 * are the words the body and the step printed, the stage the resumed invocation announced,
 * and the refusal naming the parameter the environment cannot carry together with the word of
 * the rule that refused it.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
class DeclaredParameterEnvironmentIntegrationTest {

    @TempDir
    lateinit var root: Path

    /** The store both durable invocations share. */
    private lateinit var db: Path

    /** The control root both durable invocations share. */
    private lateinit var control: Path

    /** Where the task port keeps the record of each child it launches. */
    private lateinit var supervisions: Path

    /** The workspace the steps run in. */
    private lateinit var workspace: Path

    /** How many CLI children this row has launched: each needs an op of its own. */
    private var invocations: Int = 0

    @BeforeEach
    fun material() {
        db = root.resolve("store.db")
        control = Files.createDirectories(root.resolve("control"))
        supervisions = Files.createDirectories(root.resolve("supervisions"))
        workspace = Files.createDirectories(root.resolve("workspace"))
    }

    @Test
    fun `the parameters the command line delivers reach the body and the step environment`() {
        val script = writeScript(scriptWithParameter("TARGET", "fallback"))

        val finished = runCli(
            listOf(
                "run",
                "--workspace", workspace.toString(),
                "--param", "TARGET=from-param",
                script.toString(),
            ),
            env = mapOf("TARGET" to SecretHandle.plain("from-process")),
        )

        assertEquals(0, finished.exit, "the run did not finish well: ${finished.output}")
        assertTrue(
            finished.output.contains("body-from-param"),
            "the body's env(name) view did not see the delivered value: ${finished.output}",
        )
        assertTrue(
            finished.output.contains("step-from-param"),
            "the sh step did not see the delivered value in its environment: ${finished.output}",
        )
        assertFalse(
            finished.output.contains("from-process"),
            "the process environment overwrote the declared parameter: ${finished.output}",
        )
        assertFalse(
            finished.output.contains("body-fallback"),
            "the body fell back to the declaration's default: ${finished.output}",
        )
    }

    @Test
    fun `the declared default wins over the process environment when the command line delivers nothing`() {
        val script = writeScript(scriptWithParameter("TARGET", "fallback"))

        val finished = runCli(
            listOf("run", "--workspace", workspace.toString(), script.toString()),
            env = mapOf("TARGET" to SecretHandle.plain("from-process")),
        )

        assertEquals(0, finished.exit, "the run did not finish well: ${finished.output}")
        assertTrue(
            finished.output.contains("body-fallback"),
            "the body's env(name) view did not see the declared default: ${finished.output}",
        )
        assertTrue(
            finished.output.contains("step-fallback"),
            "the sh step did not see the declared default in its environment: ${finished.output}",
        )
        assertFalse(
            finished.output.contains("from-process"),
            "the process environment overwrote the declared default: ${finished.output}",
        )
    }

    @Test
    fun `a resumed durable run builds its environment from the values it was started with`() {
        val script = writeScript(scriptWithParameter("TARGET", "fallback"))
        val process = mapOf("TARGET" to SecretHandle.plain("from-process"))

        val first = runCli(
            listOf(
                "run",
                "--db", db.toString(),
                "--control-root", control.toString(),
                "--format", "jsonl",
                "--workspace", workspace.toString(),
                "--param", "TARGET=persisted",
                script.toString(),
            ),
            env = process,
        )
        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        assertEquals(
            listOf("seen-persisted"),
            stagesOf(eventsOf(runId)),
            "the first run did not build its plan from the value it was delivered",
        )
        val mark = eventsOf(runId).maxOf { it.sequence }

        val resumed = runCli(
            listOf(
                "run",
                "--db", db.toString(),
                "--control-root", control.toString(),
                "--format", "jsonl",
                "--workspace", workspace.toString(),
                "--resume",
                script.toString(),
            ),
            env = process,
        )

        assertEquals(0, resumed.exit, "the resumed run did not finish well: ${resumed.output}")
        assertEquals(
            runId,
            runIdOf(resumed.output),
            "the resume did not reuse the run id of the run it resumed",
        )
        val ofTheResume = eventsOf(runId).filter { it.sequence > mark }
        assertEquals(
            listOf("seen-persisted"),
            stagesOf(ofTheResume),
            "the resumed invocation rebuilt its environment without the values the run was started with",
        )
        assertFalse(
            resumed.output.contains("seen-from-process"),
            "the process environment rewrote the environment of the resumed run: ${resumed.output}",
        )
    }

    @Test
    fun `a declared parameter the environment cannot carry is refused by name`() {
        val script = writeScript(scriptWithParameter(PATH_ANCHOR, AUTHOR_VALUE))

        val finished = runCli(
            listOf("run", "--workspace", workspace.toString(), script.toString()),
        )

        assertEquals(
            2,
            finished.exit,
            "a parameter the environment cannot carry was not refused as an invocation error: " +
                finished.output,
        )
        assertTrue(
            finished.output.contains(PATH_ANCHOR),
            "the refusal does not name the parameter it refuses: ${finished.output}",
        )
        assertTrue(
            finished.output.contains(ruleOfTheExport()),
            "the refusal is not the export's own: ${finished.output}",
        )
        assertFalse(
            finished.output.contains(AUTHOR_VALUE),
            "the refusal repeated the value of the parameter: ${finished.output}",
        )
    }

    /**
     * The WORD of the rule that refuses the export of [PATH_ANCHOR], read from the authority
     * that refuses it.
     *
     * The refusal the CLI prints is a sentence AROUND the word the authority declared, and
     * the sentence changes whenever the wording changes; the word is the rule itself, and
     * the rule is what the refusal has to carry. The row therefore asks for the word and
     * not for the sentence around it, and it reads the word from the authority on every run:
     * neither a rewording nor a rename of the rule turns the row red, while a refusal that
     * comes from anywhere else does.
     *
     * The word it hands back is never blank and never a one-character stub. A blank word is
     * carried by every text that holds a blank, and a one-character word is carried by
     * almost every refusal sentence, so a row that compares with either would hold whatever
     * the CLI printed and would prove nothing about the refusal: the helper refuses to hand
     * back a word with fewer than two characters that are not blanks, without freezing how
     * the rule is spelled.
     */
    private fun ruleOfTheExport(): String {
        val outcome = ParameterEnvironment.export(
            RunParameterValues.of(mapOf(PATH_ANCHOR to AUTHOR_VALUE)),
        )
        val refusal = assertInstanceOf(
            ParameterEnvironmentOutcome.Refused::class.java,
            outcome,
            "the environment carried a parameter the launcher owns: there is no rule to ask for",
        )
        val word = refusal.reason
        assertTrue(
            word.isNotBlank() && word.count { !it.isWhitespace() } > 1,
            "the rule the authority declared carries no word: the row would hold " +
                "whatever the CLI printed",
        )
        return word
    }

    /** Writes a script that declares one string parameter and prints both views of its value. */
    private fun scriptWithParameter(name: String, default: String): String = """
        pipeline {
            parameters {
                string("$name", defaultValue = "$default")
            }
            stages {
                stage("seen-" + (env("$name") ?: "absent")) {
                    sh("echo body-" + (env("$name") ?: "absent"))
                    sh("printenv $name | sed 's/^/step-/'")
                }
            }
        }
    """.trimIndent()

    /** Writes [text] as a pipeline script under the temporary root. */
    private fun writeScript(text: String): Path {
        val script = root.resolve("declared-environment.pipeline.kts")
        Files.writeString(script, text)
        return script
    }

    /**
     * Runs the CLI in a child JVM of its own through the product's durable task port, and
     * returns its exit code and everything it printed.
     *
     * @param arguments the argv after the main class
     * @param env the environment of the child, on top of the ambient one
     */
    private fun runCli(
        arguments: List<String>,
        env: Map<String, SecretHandle> = emptyMap(),
    ): Finished {
        val argv = listOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            MAIN_CLASS,
        ) + arguments
        val invocation = "cli-${++invocations}"
        val captured = CapturedOutput()
        val request = TaskExecutionRequest(
            task = TaskSpec.ExecTask(argv),
            runId = RunId(invocation),
            opId = invocation,
            timeoutMs = CLI_DEADLINE_SECONDS * 1000L,
            env = env,
            workspaceRoot = workspace.toString(),
        )
        val result = runBlocking {
            ProcessDurableTaskRuntime(supervisions, clock).execute(request, captured)
        }
        assertFalse(result.timedOut, "the CLI child did not finish")
        return Finished(result.exitCode, captured.text())
    }

    /** The run id of the launch receipt the CLI printed. */
    private fun runIdOf(output: String): String {
        val receipt = output.lineSequence()
            .mapNotNull { line ->
                runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
            }
            .firstOrNull { it["runId"] != null }
            ?: throw AssertionError("the CLI printed no launch receipt: $output")
        return receipt.getValue("runId").jsonPrimitive.content
    }

    /** Every event the store keeps of [runId], in the order of their sequences. */
    private fun eventsOf(runId: String): List<DomainEvent> {
        val admission = admitEventStore(db.toString(), EventStorePurpose.Read)
        val store = (admission as EventStoreAdmission.Admitted).store
        try {
            return store.eventsFor(runId).toList()
        } finally {
            store.close()
        }
    }

    /** The names of the stages an invocation announced, in order. */
    private fun stagesOf(events: List<DomainEvent>): List<String> =
        events.filterIsInstance<StageStarted>().map { it.stageName }

    /**
     * What a child printed on either stream.
     *
     * Stdout comes first because the launch receipt is written there; a refusal speaks on
     * stderr, and both are read as the one text an operator would see.
     */
    private class CapturedOutput : ExecutionOutputSink {
        private val stdout = ByteArrayOutputStream()
        private val stderr = ByteArrayOutputStream()

        override suspend fun append(chunk: OutputChunk) {
            val target = if (chunk.stream == TaskStream.STDERR) stderr else stdout
            synchronized(target) { target.write(chunk.data) }
        }

        /** The two streams, stdout first. */
        fun text(): String =
            String(stdout.toByteArray(), Charsets.UTF_8) + String(stderr.toByteArray(), Charsets.UTF_8)
    }

    /** The clock this lane stamps its material with: it does not move. */
    private object clock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    /** What the CLI child answered: its exit code and what it printed. */
    private data class Finished(val exit: Int, val output: String)

    private companion object {
        /** The entry point the CLI child runs. */
        const val MAIN_CLASS: String = "dev.rubentxu.pipeline.v2.application.MainKt"

        /** How long one CLI child may take: it compiles the script and runs it. */
        const val CLI_DEADLINE_SECONDS: Long = 240

        /** The name of the parameter the launcher owns: the environment cannot carry it. */
        const val PATH_ANCHOR: String = "PATH"

        /** The value the declaration of that parameter carries. */
        const val AUTHOR_VALUE: String = "/the/author/value"
    }
}
