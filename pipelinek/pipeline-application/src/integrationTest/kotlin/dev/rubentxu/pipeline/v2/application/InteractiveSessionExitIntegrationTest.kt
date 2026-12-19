package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.application.observation.SelectorCompileResult
import dev.rubentxu.pipeline.v2.application.observation.compileQuery
import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.domain.durable.TaskStream
import dev.rubentxu.pipeline.v2.scripting.CompiledScriptCache
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.ProcessDurableTaskRuntime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The refusal of the interactive session, as the PROCESS answers it.
 *
 * ## The guarantee under trial
 *
 * That a refusal of the interactive session ends the PROCESS with the code of the taxonomy
 * that owns it, and with nothing else: the sentence that names the rule that broke on
 * stderr, and no stack trace.
 *
 * ## Why the exit code cannot be read from the unit lane
 *
 * Because the exit code of a refusal is not a property of the exception: it is a property of
 * the PROCESS, and the process is the thing that ends. A unit row can read the code the
 * carrier carries, and that is a different fact: a refusal whose carrier carries the code of
 * the taxonomy can still reach the operator as the code of a failure, with the trace of the
 * exception that nobody caught.
 *
 * ## Why this instrument runs the CLI in a child JVM
 *
 * Because that is the only way to observe the exit code of the process and the bytes it
 * printed. The child is started through the product's own durable task port, with the
 * classpath of this tree, so what answers is the entry point of this tree and not a
 * distribution.
 *
 * ## What the child cannot have
 *
 * A terminal. The child's standard output is a pipe, so the console of the process does not
 * exist, and an invocation that asks for the parameters of a run has no terminal to ask on.
 * That is the refusal this lane measures.
 *
 * ## What this does not freeze
 *
 * The wording of the sentence, the words of the rules and the name of the script. The rows
 * assert the FORM of the sentence and the code of the process, and they read the word of the
 * rule from the authority that declares it.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
class InteractiveSessionExitIntegrationTest {

    @TempDir
    lateinit var root: Path

    /** The directory the scripts live in; the manifest of a script sits next to it. */
    private lateinit var scripts: Path

    /** The workspace the steps of a run would run in. */
    private lateinit var workspace: Path

    /** Where the task port keeps the record of each child it launches. */
    private lateinit var supervisions: Path

    /** How many CLI children this row has launched: each needs an op of its own. */
    private var invocations: Int = 0

    @BeforeEach
    fun material() {
        scripts = Files.createDirectories(root.resolve("scripts"))
        workspace = Files.createDirectories(root.resolve("workspace"))
        supervisions = Files.createDirectories(root.resolve("supervisions"))
        writeScript()
    }

    @Test
    fun `an invocation that cannot ask is refused with the code of the taxonomy`() {
        approve(SCRIPT)
        val script = scripts.resolve(SCRIPT)

        val finished = runCli(
            listOf(
                "run",
                "--workspace",
                workspace.toString(),
                "--interactive",
                script.toString(),
            ),
        )

        assertEquals(
            2,
            finished.exit,
            "the refusal did not leave the process with the code of the taxonomy: ${finished.output}",
        )
        assertTrue(
            finished.output.contains(InteractiveRefusal.NoTerminal.reason),
            "the refusal does not carry the word of the rule: ${finished.output}",
        )
        assertNoTrace(finished.output)
    }

    @Test
    fun `a script with no approved manifest is refused with the code of the taxonomy`() {
        val script = scripts.resolve(SCRIPT)

        val finished = runCli(
            listOf(
                "run",
                "--workspace",
                workspace.toString(),
                "--interactive",
                script.toString(),
            ),
        )

        assertEquals(
            2,
            finished.exit,
            "the refusal did not leave the process with the code of the taxonomy: ${finished.output}",
        )
        assertTrue(
            REFUSAL.containsMatchIn(finished.output),
            "the refusal does not have the form the CLI answers with: ${finished.output}",
        )
        assertNoTrace(finished.output)
    }

    /**
     * Writes the manifest of [name] the way an operator does: `validate --parameter-manifest`
     * prints it, and the operator places it next to the script.
     */
    private fun approve(name: String) {
        val script = scripts.resolve(name)
        val config = (
            CliExecutionParser.parse(
                arrayOf("validate", "--parameter-manifest", script.toString()),
            ) as CliParseResult.Parsed
            ).flags
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = validateScript(
            config = config,
            scriptPath = script,
            secretPatternRegistry = SecretPatternRegistry(),
            compiledQuery = (compileQuery(config.query) as SelectorCompileResult.Ok).value,
            outputProtocol = OutputProtocol.Published,
            cache = CompiledScriptCache.Disabled,
            out = PrintStream(out, true, Charsets.UTF_8.name()),
            err = PrintStream(err, true, Charsets.UTF_8.name()),
        )
        assertEquals(CliExit.SUCCESS, exit, "validate wrote no manifest: ${err.toString(Charsets.UTF_8)}")
        Files.writeString(scripts.resolve(name + ParameterManifest.SUFFIX), out.toString(Charsets.UTF_8))
    }

    /** Writes the script of these rows and returns it. */
    private fun writeScript(): Path {
        val script = scripts.resolve(SCRIPT)
        Files.writeString(script, SCRIPT_BODY)
        return script
    }

    /**
     * Runs the CLI in a child JVM of its own through the product's durable task port, and
     * returns its exit code and everything it printed.
     *
     * @param arguments the argv after the main class
     */
    private fun runCli(arguments: List<String>): Finished {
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
            env = emptyMap(),
            workspaceRoot = workspace.toString(),
        )
        val result = runBlocking {
            ProcessDurableTaskRuntime(supervisions, clock).execute(request, captured)
        }
        assertFalse(result.timedOut, "the CLI child did not finish")
        return Finished(result.exitCode, captured.text())
    }

    /**
     * Asserts that the child printed no stack frame.
     *
     * The frame is the FORM of a trace and the form is what a reader sees: a refusal that
     * ends the process with the code of the taxonomy names the rule that broke and nothing
     * else. A frame would say that the product failed where it did not understand a
     * request.
     */
    private fun assertNoTrace(output: String) {
        val frames = output.lineSequence().filter { it.startsWith("\tat ") }.toList()
        assertTrue(frames.isEmpty(), "the process printed a stack trace: $frames")
    }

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

        /** The name of the script these rows run. */
        const val SCRIPT: String = "interactive-session.pipeline.kts"

        /**
         * The form the CLI answers a refusal of the parameters with: the subject, the word of
         * the rule and the detail that says which rule it was.
         */
        val REFUSAL: Regex = Regex(
            "the (parameter '[^']+'|parameters of the run|snapshot of the parameters) " +
                "(is|are) refused: ([a-z0-9-]+) \\((.+)\\)",
        )

        /**
         * A script that declares a parameter with no default, so the judge demands it and the
         * session has something to ask for.
         */
        val SCRIPT_BODY: String = """
            pipeline {
                parameters {
                    string("target")
                }
                stages {
                    stage("built") {
                        sh("echo the-body-ran")
                    }
                }
            }
        """.trimIndent()
    }
}
