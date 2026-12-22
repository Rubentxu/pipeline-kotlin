package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.domain.durable.TaskStream
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import dev.rubentxu.pipeline.v2.dsl.ParameterDescription
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.task.ProcessDurableTaskRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
 * The authorized option provider, at the real startup, in both worlds.
 *
 * ## The guarantee under trial
 *
 * That a run whose declaration takes its texts from a provider is admitted by the STARTUP
 * the product ships —the CLI entry in a child JVM, volatile and durable alike— when the
 * composition of that startup authorizes the provider the declaration names: a value the
 * provider offers runs, a value it withdrew is refused as stale before any step, a provider
 * that fails refuses with its own word, and a declaration that names a provider nobody
 * authorized is refused by name. And that a parameter which is INACTIVE in this run —its
 * condition does not hold, so the run carries no value for it— neither refuses the run nor
 * is asked about, whatever provider it names; and that a durable resume decides exactly as
 * the first invocation decided.
 *
 * ## Why this instrument is the startup and not the resolver
 *
 * Because the defect lived in the composition: the registry reached the resolver was built
 * by nobody, and a double that injects a registry proves the resolver, not the startup. The
 * controlled provider reaches these rows the way a deployment-installed one does —by the
 * service file on this lane's classpath, which the child JVM inherits with the classpath of
 * this tree— and the rows ask the product's own entry point, in its own process, over real
 * scripts. The interactive rows ask the session the startup asks with, in this process,
 * because a child without a terminal cannot be asked a question at all.
 *
 * ## What this does not freeze
 *
 * How long a child takes, and the words around the refusal sentence. The words of the rules
 * are read from the authorities that declare them.
 */
@Timeout(value = 900, unit = TimeUnit.SECONDS)
class OptionProviderStartupIntegrationTest {

    @TempDir
    lateinit var root: Path

    private lateinit var scripts: Path
    private lateinit var workspace: Path
    private lateinit var supervisions: Path
    private lateinit var db: Path
    private lateinit var control: Path

    /** How many CLI children this lane has launched: each needs an op of its own. */
    private var invocations: Int = 0

    @BeforeEach
    fun material() {
        scripts = Files.createDirectories(root.resolve("scripts"))
        workspace = Files.createDirectories(root.resolve("workspace"))
        supervisions = Files.createDirectories(root.resolve("supervisions"))
        db = root.resolve("store.db")
        control = Files.createDirectories(root.resolve("control"))
        ControlledOptionProvider.reset()
    }

    @Test
    fun `a value the authorized provider offers runs volatile and durable`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")

        val volatileRun = runCli(volatileArguments(script, params), MODE_OFFER)
        assertEquals(0, volatileRun.exit, "the volatile run refused an offered value: ${volatileRun.output}")

        val durableRun = runCli(durableArguments(script, params), MODE_OFFER)
        assertEquals(0, durableRun.exit, "the durable run refused an offered value: ${durableRun.output}")
    }

    @Test
    fun `a withdrawn value is refused as stale in both worlds before any step`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")
        val stale = RunInputsRefusal.TheOptionIsStale("branch").reason

        val volatileRun = runCli(volatileArguments(script, params), MODE_WITHDRAWN)
        assertEquals(2, volatileRun.exit, "the volatile run accepted a withdrawn value: ${volatileRun.output}")
        assertTrue(volatileRun.output.contains(stale), "the volatile refusal does not name the stale rule: ${volatileRun.output}")
        assertFalse(volatileRun.output.contains(BODY_WORD), "the volatile run executed a step: ${volatileRun.output}")

        val durableRun = runCli(durableArguments(script, params), MODE_WITHDRAWN)
        assertEquals(2, durableRun.exit, "the durable run accepted a withdrawn value: ${durableRun.output}")
        assertTrue(durableRun.output.contains(stale), "the durable refusal does not name the stale rule: ${durableRun.output}")
        assertFalse(durableRun.output.contains(BODY_WORD), "the durable run executed a step: ${durableRun.output}")
    }

    @Test
    fun `a provider that fails refuses the run with its own word before any step`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")
        val word = OptionRefusal.TheProviderRefused("branch", CONTROLLED_PROVIDER, "the controlled provider is down").reason

        val finished = runCli(volatileArguments(script, params), MODE_FAIL)

        assertEquals(2, finished.exit, "the run accepted a value whose provider failed: ${finished.output}")
        assertTrue(finished.output.contains(word), "the refusal does not carry the provider's word: ${finished.output}")
        assertFalse(finished.output.contains(BODY_WORD), "the run executed a step: ${finished.output}")
    }

    @Test
    fun `a provider nobody authorized is refused by name in the volatile run`() {
        val script = writeDynamicScript(UNKNOWN_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")
        val word = OptionRefusal.TheProviderIsNotAuthorized("branch", UNKNOWN_PROVIDER).reason

        val finished = runCli(volatileArguments(script, params), MODE_OFFER)

        assertEquals(2, finished.exit, "the run accepted a provider nobody authorized: ${finished.output}")
        assertTrue(finished.output.contains(word), "the refusal does not name the unauthorized provider: ${finished.output}")
        assertFalse(finished.output.contains(BODY_WORD), "the run executed a step: ${finished.output}")
    }

    @Test
    fun `an inactive optional parameter neither refuses nor is asked in either world`() {
        val script = writeInactiveScript()
        val params = listOf("--param", "mode=fast")

        val volatileRun = runCli(volatileArguments(script, params), MODE_OFFER)
        assertEquals(0, volatileRun.exit, "the inactive parameter refused the volatile run: ${volatileRun.output}")

        val durableRun = runCli(durableArguments(script, params), MODE_OFFER)
        assertEquals(0, durableRun.exit, "the inactive parameter refused the durable run: ${durableRun.output}")
    }

    @Test
    fun `a durable resume decides as the first invocation decided`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")

        val first = runCli(durableArguments(script, params), MODE_OFFER)
        assertEquals(0, first.exit, "the first durable run did not finish well: ${first.output}")

        val resumed = runCli(durableArguments(script, params, "--resume"), MODE_OFFER)
        assertEquals(0, resumed.exit, "the resume decided otherwise than the first invocation: ${resumed.output}")
    }

    @Test
    fun `a durable resume does not reevaluate a catalog that changed since the run started`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")

        val first = runCli(durableArguments(script, params), MODE_OFFER)
        assertEquals(0, first.exit, "the first durable run did not finish well: ${first.output}")

        val resumed = runCli(durableArguments(script, params, "--resume"), MODE_WITHDRAWN)
        assertEquals(
            0,
            resumed.exit,
            "the resume reevaluated a mutable catalog: ${resumed.output}",
        )
    }

    /**
     * A stale `--rerun` publishes nothing, and the admitted run resumes unasked.
     *
     * The first run is admitted while the catalog offers `main`. A rerun started
     * after `main` was withdrawn records its inputs but is refused as stale, so its
     * identity never becomes the recoverable one. The resume that follows selects
     * the admitted run, executes it without asking the provider — the admission it
     * started with is the admission it keeps — and never executes the stale candidate.
     */
    @Test
    fun `a stale rerun does not displace the admitted run, whose resume asks no provider`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val params = listOf("--param", "repo=acme/app", "--param", "branch=main")
        val stale = RunInputsRefusal.TheOptionIsStale("branch").reason

        val first = runCli(durableArguments(script, params), MODE_OFFER)
        assertEquals(0, first.exit, "the first durable run did not finish well: ${first.output}")
        val admittedRunId = runIdOf(first.output)

        val refused = runCli(durableArguments(script, params, "--rerun"), MODE_WITHDRAWN)
        assertEquals(2, refused.exit, "the stale rerun was admitted: ${refused.output}")
        assertTrue(refused.output.contains(stale), "the stale refusal does not name the stale rule: ${refused.output}")
        assertFalse(refused.output.contains(BODY_WORD), "the stale candidate executed a step: ${refused.output}")

        Files.deleteIfExists(root.resolve("questions.count"))
        val resumed = runCli(durableArguments(script, params, "--resume"), MODE_WITHDRAWN)
        assertEquals(0, resumed.exit, "the resume executed the stale candidate or reevaluated the catalog: ${resumed.output}")
        assertEquals(admittedRunId, runIdOf(resumed.output), "the resume did not select the admitted run")
        assertEquals(
            0,
            linesOf(root.resolve("questions.count")),
            "the resume asked the provider about a run admitted when it started",
        )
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

    @Test
    fun `locally invalid CLI inputs reach no provider question`() {
        val script = writeDynamicScript(CONTROLLED_PROVIDER)
        val unknownWord = RunInputsRefusal.TheParameterIsUnknown("undeclared").reason

        Files.deleteIfExists(root.resolve("questions.count"))
        val invalid = runCli(
            volatileArguments(
                script,
                listOf(
                    "--param", "repo=acme/app",
                    "--param", "branch=main",
                    "--param", "undeclared=x",
                ),
            ),
            MODE_OFFER,
        )
        assertEquals(2, invalid.exit, "the CLI accepted an unknown parameter: ${invalid.output}")
        assertTrue(
            invalid.output.contains(unknownWord),
            "the CLI refusal did not name the local rule: ${invalid.output}",
        )
        assertEquals(0, linesOf(root.resolve("questions.count")))
    }

    /** How many provider questions a child counted in [file]; no file reads as none. */
    private fun linesOf(file: Path): Int =
        if (Files.exists(file)) Files.readAllLines(file).size else 0

    @Test
    fun `the interactive session asks an authorized parameter once and accepts its answer`() {
        ControlledOptionProvider.modeOverride = MODE_OFFER
        val declaration = dynamicDeclaration(CONTROLLED_PROVIDER)
        val answers = ScriptedAnswers(mapOf("repo" to "acme/app", "branch" to "main"))

        val values = InteractiveParameters.answer(
            declaration = declaration,
            descriptor = ParameterDescription.of(declaration),
            delivered = emptyMap(),
            source = answers,
        )

        assertEquals("main", values["branch"], "the session did not keep the authorized answer")
        assertEquals(listOf("repo", "branch"), answers.asked, "the session asked the wrong questions")
    }

    @Test
    fun `the interactive session does not ask for a parameter no provider can answer`() {
        ControlledOptionProvider.modeOverride = MODE_OFFER
        val declaration = dynamicDeclaration(UNKNOWN_PROVIDER)
        val answers = ScriptedAnswers(mapOf("repo" to "acme/app", "branch" to "main"))
        val word = OptionRefusal.TheProviderIsNotAuthorized("branch", UNKNOWN_PROVIDER).reason

        val refusal = captureRefusal {
            InteractiveParameters.answer(
                declaration = declaration,
                descriptor = ParameterDescription.of(declaration),
                delivered = emptyMap(),
                source = answers,
            )
        }

        assertEquals(listOf("repo"), answers.asked, "the session asked for a value nobody can offer: ${answers.asked}")
        assertTrue(
            refusal.exit.message.contains(word),
            "the refusal does not carry the word of the engine: '${refusal.exit.message}'",
        )
    }

    /** Writes the script whose `branch` parameter takes its texts from [providerId]. */
    private fun writeDynamicScript(providerId: String): Path {
        val script = scripts.resolve("dynamic-$providerId.pipeline.kts")
        Files.writeString(
            script,
            """
            pipeline {
                parameters {
                    string("repo")
                    dynamic("branch", providerId = "$providerId") {
                        dependsOn("repo")
                    }
                }
                stages {
                    stage("built") {
                        sh("echo $BODY_WORD")
                    }
                }
            }
            """.trimIndent(),
        )
        return script
    }

    /** Writes the script whose dynamic parameter is inactive unless `mode` is `advanced`. */
    private fun writeInactiveScript(): Path {
        val script = scripts.resolve("inactive.pipeline.kts")
        Files.writeString(
            script,
            """
            pipeline {
                parameters {
                    string("mode", defaultValue = "fast")
                    dynamic("branch", providerId = "$UNKNOWN_PROVIDER", required = false)
                    activeIf("branch") { field("mode") isEqualTo text("advanced") }
                }
                stages {
                    stage("built") {
                        sh("echo $BODY_WORD")
                    }
                }
            }
            """.trimIndent(),
        )
        return script
    }

    /** The declaration the interactive rows ask the session about. */
    private fun dynamicDeclaration(providerId: String): List<ParameterSpec> = listOf(
        ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
        ParameterSpec(
            name = "branch",
            type = RunInputs.TYPE_DYNAMIC,
            options = ParameterOptionSource(
                providerId = providerId,
                dependencies = listOf(OptionDependency("repo", RunInputs.TYPE_STRING)),
            ),
        ),
    )

    /** The argv of a volatile invocation: `run` with a workspace and no database. */
    private fun volatileArguments(script: Path, params: List<String>): List<String> =
        listOf("run", "--workspace", workspace.toString()) + params + script.toString()

    /** The argv of a durable invocation over this lane's store and control root. */
    private fun durableArguments(script: Path, params: List<String>, vararg extra: String): List<String> =
        listOf(
            "run",
            "--db", db.toString(),
            "--control-root", control.toString(),
            "--format", "jsonl",
        ) + params + extra + script.toString()

    /**
     * Runs the CLI in a child JVM of its own through the product's durable task port, with
     * the controlled provider in [mode], and returns its exit code and what it printed.
     */
    private fun runCli(arguments: List<String>, mode: String): Finished {
        val fullArgv = listOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-D${ControlledOptionProvider.MODE_PROPERTY}=$mode",
            "-D${ControlledOptionProvider.COUNT_FILE_PROPERTY}=${root.resolve("questions.count")}",
            "-cp",
            System.getProperty("java.class.path"),
            MAIN_CLASS,
        ) + arguments
        val invocation = "cli-${++invocations}"
        val captured = CapturedOutput()
        val request = TaskExecutionRequest(
            task = TaskSpec.ExecTask(fullArgv),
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

    /** The refusal [block] raised, with the sentence it printed. */
    private fun captureRefusal(block: () -> Unit): Refusal {
        val bytes = ByteArrayOutputStream()
        val original = System.err
        System.setErr(java.io.PrintStream(bytes, true, Charsets.UTF_8.name()))
        try {
            block()
        } catch (refused: CommandRefused) {
            System.err.flush()
            return Refusal(refused.exit, bytes.toString(Charsets.UTF_8))
        } finally {
            System.setErr(original)
        }
        throw AssertionError("the call did not refuse the run")
    }

    /** What a child printed on either stream, stdout first. */
    private class CapturedOutput : ExecutionOutputSink {
        private val stdout = ByteArrayOutputStream()
        private val stderr = ByteArrayOutputStream()

        override suspend fun append(chunk: OutputChunk) {
            val target = if (chunk.stream == TaskStream.STDERR) stderr else stdout
            synchronized(target) { target.write(chunk.data) }
        }

        fun text(): String =
            String(stdout.toByteArray(), Charsets.UTF_8) + String(stderr.toByteArray(), Charsets.UTF_8)
    }

    /** A source that answers the scripted texts and records what it was asked. */
    private class ScriptedAnswers(
        private val answers: Map<String, String>,
    ) : ParameterAnswerSource {
        val asked: MutableList<String> = mutableListOf()

        override fun answer(prompt: ParameterPrompt): String? {
            asked += prompt.name
            return answers[prompt.name]
        }
    }

    /** The refusal the interactive session raised. */
    private data class Refusal(val exit: CliExit, val stderr: String)

    /** What the CLI child answered: its exit code and what it printed. */
    private data class Finished(val exit: Int, val output: String)

    /** The clock this lane stamps its material with: it does not move. */
    private object clock : Clock {
        override fun now(): Instant = Instant.EPOCH
    }

    private companion object {
        const val MAIN_CLASS: String = "dev.rubentxu.pipeline.v2.application.MainKt"
        const val CLI_DEADLINE_SECONDS: Long = 240
        const val BODY_WORD: String = "the-body-ran"
        const val CONTROLLED_PROVIDER: String = ControlledOptionProvider.PROVIDER_ID
        const val UNKNOWN_PROVIDER: String = "nobody-registered"
        const val MODE_OFFER: String = ControlledOptionProvider.MODE_OFFER
        const val MODE_WITHDRAWN: String = ControlledOptionProvider.MODE_WITHDRAWN
        const val MODE_FAIL: String = ControlledOptionProvider.MODE_FAIL
    }
}

