package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.domain.durable.TaskStream
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.RunCorrelated
import dev.rubentxu.pipeline.v2.events.StageStarted
import dev.rubentxu.pipeline.v2.events.durable.EventStoreAdmission
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.events.durable.admitEventStore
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
 * The durable replay reproduces the inputs of the run it replays.
 *
 * ## The guarantee under trial
 *
 * A durable run keeps the values it was STARTED with, and every invocation that reaches the
 * same run id builds its plan from those values — not from the values of the invocation that
 * reaches it. Two invocations of the `--resume` verb reproduce it:
 *
 *  - a resume that delivers NOTHING rebuilds the plan the run was started with, so the stage
 *    a delivered value gated is still part of it and is announced again by the resumed
 *    invocation;
 *  - a resume that delivers OTHER values is refused by name, before any receipt, compilation
 *    or step of that invocation happens, because a run that already ran does not gain a stage
 *    somebody asked for after the fact.
 *
 * ## Why this instrument runs the CLI in a child JVM
 *
 * Because the defect this file measures lived in the boundary between two invocations: the
 * run id is reused from the control root, the store keeps the journal of the first
 * invocation, and the second invocation is another process reading the same two places. A
 * test that called the compiler twice in one process would prove that a map is honoured and
 * nothing about which map a resume chooses.
 *
 * ## What this does not freeze
 *
 * How long a child takes, and the words around the events: the fact is which stages the
 * resumed invocation announces and whether a refused resume touched the journal at all.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
class DurableResumeInputsIntegrationTest {

    @TempDir
    lateinit var root: Path

    /** The store both invocations share. */
    private lateinit var db: Path

    /** The control root both invocations share. */
    private lateinit var control: Path

    /** Where the task port keeps the record of each child it launches. */
    private lateinit var supervisions: Path

    /** How many CLI children this row has launched: each needs an op of its own. */
    private var invocations: Int = 0

    @BeforeEach
    fun material() {
        db = root.resolve("store.db")
        control = Files.createDirectories(root.resolve("control"))
        supervisions = Files.createDirectories(root.resolve("supervisions"))
    }

    @Test
    fun `a resumed run rebuilds the plan from the values it was started with`() {
        val script = writeScript()
        val first = run("deploy=true", script = script)

        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val recorded = eventsOf(runId)
        assertEquals(
            listOf("base", "deploy"),
            stagesOf(recorded),
            "the first run did not announce the stage the delivered value gates",
        )

        val resumed = run(script = script, extra = arrayOf("--resume"))

        assertEquals(0, resumed.exit, "the resumed run did not finish well: ${resumed.output}")
        assertEquals(
            runId,
            runIdOf(resumed.output),
            "the resume did not reuse the run id of the run it resumed",
        )
        val mark = recorded.maxOf { it.sequence }
        val ofTheResume = eventsOf(runId).filter { it.sequence > mark }
        assertEquals(
            listOf("base", "deploy"),
            stagesOf(ofTheResume),
            "the resumed invocation rebuilt the plan without the stage the run was started with",
        )
    }

    @Test
    fun `a resumed run refuses values that would change the plan it was started with`() {
        val script = writeScript()
        val first = run(script = script)

        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val recorded = eventsOf(runId)
        assertEquals(
            listOf("base"),
            stagesOf(recorded),
            "the first run did not run with the default its declaration carries",
        )

        val resumed = run("deploy=true", script = script, extra = arrayOf("--resume"))

        assertEquals(
            2,
            resumed.exit,
            "the resume that delivers other parameters was not refused as an invocation error: " +
                resumed.output,
        )
        assertTrue(
            resumed.output.contains("deploy"),
            "the refusal does not name the parameter it refuses: ${resumed.output}",
        )
        assertTrue(
            resumed.output.contains(runId),
            "the refusal does not name the run whose parameters it protects: ${resumed.output}",
        )
        assertFalse(
            resumed.output.contains("deploying"),
            "the refused resume executed a step: ${resumed.output}",
        )
        assertEquals(
            recorded.size,
            eventsOf(runId).size,
            "the refused resume wrote into the journal of a run it could not reproduce",
        )
    }

    /**
     * A run whose record was lost is refused instead of rebuilt from the defaults.
     *
     * The delivered value is lost with the record, and a resume that rebuilt the plan from
     * the declaration's defaults would silently drop the stage the journal already records
     * — a changed default substituting the input the run was started with. The resume is
     * refused as an invocation error, naming the run, before anything is recompiled, and
     * writes nothing into the journal of the run it could not reproduce.
     */
    @Test
    fun `a run whose record was lost is refused instead of rebuilt from the defaults`() {
        val script = writeScript()
        val first = run("deploy=true", script = script)

        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val recorded = eventsOf(runId)
        assertEquals(
            listOf("base", "deploy"),
            stagesOf(recorded),
            "the first run did not announce the stage the delivered value gates",
        )

        Files.delete(RunInputsCarrier.pathOf(control, runId))

        val resumed = run(script = script, extra = arrayOf("--resume"))

        assertEquals(
            2,
            resumed.exit,
            "the resume over a lost record was not refused as an invocation error: " +
                resumed.output,
        )
        assertTrue(
            resumed.output.contains(runId),
            "the refusal does not name the run whose record is lost: ${resumed.output}",
        )
        assertTrue(
            resumed.output.contains("--rerun"),
            "the refusal does not name the way out: ${resumed.output}",
        )
        assertEquals(
            recorded.size,
            eventsOf(runId).size,
            "the refused resume wrote into the journal of a run it could not reproduce",
        )
    }

    /**
     * A resumed run answers to the correlation it was started with.
     *
     * The first invocation delivers a correlation token and the resume delivers
     * none: the resumed receipt and its durable correlation event carry the
     * STORED token, so the receipt an operator joined on the first attempt
     * still joins the resumed one. A fresh token here would orphan every
     * record the invoker joined by correlation.
     */
    @Test
    fun `a resumed run keeps the correlation it was started with`() {
        val script = writeScript()
        val first = run(script = script, extra = arrayOf("--correlation-id", "corr-pkh882"))

        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        assertEquals(
            "corr-pkh882",
            correlationOf(first.output),
            "the first run did not publish the correlation it was given",
        )
        val recorded = eventsOf(runId)
        val mark = recorded.maxOf { it.sequence }

        val resumed = run(script = script, extra = arrayOf("--resume"))

        assertEquals(0, resumed.exit, "the resumed run did not finish well: ${resumed.output}")
        assertEquals(
            runId,
            runIdOf(resumed.output),
            "the resume did not reuse the run id of the run it resumed",
        )
        assertEquals(
            "corr-pkh882",
            correlationOf(resumed.output),
            "the resumed receipt does not carry the stored correlation",
        )
        val ofTheResume = eventsOf(runId).filter { it.sequence > mark }
        assertEquals(
            listOf("corr-pkh882"),
            correlationsOf(ofTheResume).distinct(),
            "the resumed invocation correlated itself with a fresh token",
        )
    }

    /**
     * A resumed run whose record lost its values field is refused.
     *
     * The durable writer always writes the field, so a recorded file without
     * it is an incomplete entry, not a run that delivered nothing: the resume
     * refuses as an invocation error, naming the rule, and writes nothing
     * into the journal of the run it could not reproduce.
     */
    @Test
    fun `a resumed run whose record lost its values is refused instead of read as empty`() {
        val script = writeScript()
        val first = run("deploy=true", script = script)

        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val recorded = eventsOf(runId)
        assertEquals(
            listOf("base", "deploy"),
            stagesOf(recorded),
            "the first run did not announce the stage the delivered value gates",
        )

        val file = RunInputsCarrier.pathOf(control, runId)
        Files.writeString(file, """{"schema":"${RunInputsReader.SCHEMA}"}""")

        val resumed = run(script = script, extra = arrayOf("--resume"))

        assertEquals(
            2,
            resumed.exit,
            "the resume over a record without values was not refused as an invocation error: " +
                resumed.output,
        )
        assertTrue(
            resumed.output.contains("the-snapshot-carries-no-values"),
            "the refusal does not name the rule it broke: ${resumed.output}",
        )
        assertFalse(
            resumed.output.contains("deploying"),
            "the refused resume executed a step: ${resumed.output}",
        )
        assertEquals(
            recorded.size,
            eventsOf(runId).size,
            "the refused resume wrote into the journal of a run it could not reproduce",
        )
    }

    /**
     * A resumed run over a three-line durable identity record is refused.
     *
     * The last-run record carries one line (legacy) or two (modern); a third
     * line is an ambiguous durable entry no writer produces. The resume
     * refuses while selecting the run, before any lease, receipt or step of
     * that invocation, and the journal keeps exactly the first run's events.
     */
    @Test
    fun `a resumed run over a three-line durable record is refused`() {
        val script = writeScript()
        val first = run("deploy=true", script = script)

        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val recorded = eventsOf(runId)
        assertEquals(
            listOf("base", "deploy"),
            stagesOf(recorded),
            "the first run did not announce the stage the delivered value gates",
        )

        val record = Files.newDirectoryStream(control.resolve("last-run")).use { stream ->
            stream.single()
        }
        Files.writeString(record, Files.readString(record) + "unexpected\n")

        val resumed = run(script = script, extra = arrayOf("--resume"))

        assertEquals(
            2,
            resumed.exit,
            "the resume over a three-line record was not refused as an invocation error: " +
                resumed.output,
        )
        assertTrue(
            resumed.output.contains("neither a legacy identity nor a valid correlation line"),
            "the refusal does not name the shape it refuses: ${resumed.output}",
        )
        assertFalse(
            resumed.output.contains("deploying"),
            "the refused resume executed a step: ${resumed.output}",
        )
        assertEquals(
            recorded.size,
            eventsOf(runId).size,
            "the refused resume wrote into the journal of a run it could not reproduce",
        )
    }

    /**
     * A `--rerun` cut before its lease is taken does not displace the resumable run.
     *
     * The lease directory is occupied by a file, so the fresh candidate records its
     * inputs but cannot confirm its ownership, and its identity must not be published.
     * Once the occupation is lifted, a `--resume` still selects the run recorded first,
     * with the correlation it was started with: the interrupted candidate is withdrawn.
     */
    @Test
    fun `a rerun cut before its lease does not displace the resumable run`() {
        val script = writeScript()
        val first = run("deploy=true", script = script, extra = arrayOf("--correlation-id", "corr-original"))
        val runId = runIdOf(first.output)
        Files.move(control.resolve("leases"), root.resolve("leases-saved")).also { Files.createFile(control.resolve("leases")) }
        run(script = script, extra = arrayOf("--rerun", "--correlation-id", "corr-candidate"))
        root.resolve("leases-saved").also { Files.delete(control.resolve("leases")) }.let { Files.move(it, control.resolve("leases")) }
        val resumed = run(script = script, extra = arrayOf("--resume"))
        assertEquals(listOf(runId, "corr-original"), listOf(runIdOf(resumed.output), correlationOf(resumed.output)), "displaced by interrupted candidate")
    }

    /**
     * A `--rerun` refused at admission does not displace the resumable run.
     *
     * Persisting values and admitting them are different facts: the candidate records
     * its inputs and takes its lease, but the declaration refuses a name it does not
     * declare. Its identity must not be published before that admission concludes, so
     * the record still names the first run, and a `--resume` selects and executes that
     * run — with its correlation — without executing the refused candidate.
     */
    @Test
    fun `a rerun refused at admission does not displace the resumable run`() {
        val script = writeScript()
        val first = run("deploy=true", script = script, extra = arrayOf("--correlation-id", "corr-original"))
        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val refused = run(
            "deploy=true",
            script = script,
            extra = arrayOf("--rerun", "--correlation-id", "corr-candidate", "--param", "extra=x"),
        )
        assertEquals(
            2,
            refused.exit,
            "the rerun the declaration refuses was admitted: ${refused.output}",
        )
        assertTrue(
            refused.output.contains("extra"),
            "the refusal does not name the parameter it refuses: ${refused.output}",
        )
        assertFalse(
            refused.output.contains("deploying"),
            "the refused candidate executed a step: ${refused.output}",
        )
        val record = Files.newDirectoryStream(control.resolve("last-run")).use { it.single() }
        assertEquals(
            listOf(runId, "corr-original"),
            Files.readAllLines(record).map { it.trim() },
            "the refused candidate published its identity over the admitted run",
        )
        val resumed = run(script = script, extra = arrayOf("--resume"))
        assertEquals(0, resumed.exit, "the resume did not finish well: ${resumed.output}")
        assertEquals(
            listOf(runId, "corr-original"),
            listOf(runIdOf(resumed.output), correlationOf(resumed.output)),
            "the resume executed the refused candidate instead of the admitted run",
        )
    }

    /**
     * A volatile run refused at admission does not displace the durable run.
     *
     * The volatile world has no lease to confirm its candidate, so it persists the
     * inputs first — but publishing its identity over a shared control root waits for
     * the same admission: a volatile candidate the declaration refuses leaves the
     * durable record naming the run that was admitted, and the next `--resume`
     * executes that run.
     */
    @Test
    fun `a volatile run refused at admission does not displace the durable run`() {
        val script = writeScript()
        val first = run("deploy=true", script = script, extra = arrayOf("--correlation-id", "corr-original"))
        assertEquals(0, first.exit, "the first run did not finish well: ${first.output}")
        val runId = runIdOf(first.output)
        val volatile = runCli(
            listOf(
                "run", "--control-root", control.toString(), "--format", "jsonl",
                "--param", "deploy=true", "--param", "extra=x", script.toString(),
            ),
        )
        assertEquals(
            2,
            volatile.exit,
            "the volatile run the declaration refuses was admitted: ${volatile.output}",
        )
        val record = Files.newDirectoryStream(control.resolve("last-run")).use { it.single() }
        assertEquals(
            listOf(runId, "corr-original"),
            Files.readAllLines(record).map { it.trim() },
            "the refused volatile candidate published its identity over the admitted run",
        )
        val resumed = run(script = script, extra = arrayOf("--resume"))
        assertEquals(0, resumed.exit, "the resume did not finish well: ${resumed.output}")
        assertEquals(
            runId,
            runIdOf(resumed.output),
            "the resume executed the refused volatile candidate instead of the admitted run",
        )
    }

    /**
     * A volatile run over a shared control root persists its inputs beside its identity.
     *
     * Without a database nothing survives the process by design, but a control root the
     * operator names explicitly is the same root a durable run keeps its registry in: a
     * volatile run that published its identity there without its inputs would leave the
     * next durable selection pointing at a run that carries no recorded parameters.
     */
    @Test
    fun `a volatile run over a shared control root persists its inputs beside its identity`() {
        val script = writeScript()
        val volatile = runCli(listOf("run", "--control-root", control.toString(), "--format", "jsonl", "--param", "deploy=true", script.toString()))
        val published = Files.readAllLines(Files.newDirectoryStream(control.resolve("last-run")).use { it.single() }).first().trim()
        assertEquals(mapOf("deploy" to "true"), RunInputsReader.readRecorded(RunInputsCarrier.pathOf(control, published)),
            "the published run carries no record of its values: ${volatile.output}")
    }

    /** The script: a boolean parameter gates whether the plan declares a second stage. */
    private fun writeScript(): Path {
        val script = root.resolve("deploy-gate.pipeline.kts")
        Files.writeString(script, SCRIPT)
        return script
    }

    /**
     * One invocation of the CLI's `run` verb over the durable store of this lane.
     *
     * @param parameter the `--param` value to deliver, or null to deliver none
     * @param script the script to run
     * @param extra options placed before the positional script
     */
    private fun run(
        parameter: String? = null,
        script: Path,
        extra: Array<String> = emptyArray(),
    ): Finished {
        val arguments = mutableListOf(
            "run",
            "--db",
            db.toString(),
            "--control-root",
            control.toString(),
            "--format",
            "jsonl",
        )
        parameter?.let { arguments += listOf("--param", it) }
        arguments += extra
        arguments += script.toString()
        return runCli(arguments)
    }

    /**
     * Runs the CLI in a child JVM of its own through the product's durable task port, and
     * returns its exit code and everything it printed.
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
            workspaceRoot = Path.of(arguments.last()).parent?.toString(),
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

    /** The correlation the launch receipt of an invocation published. */
    private fun correlationOf(output: String): String {
        val receipt = output.lineSequence()
            .mapNotNull { line ->
                runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
            }
            .firstOrNull { it["correlationId"] != null }
            ?: throw AssertionError("the CLI printed no launch receipt: $output")
        return receipt.getValue("correlationId").jsonPrimitive.content
    }

    /** The correlations the durable correlation events of [events] carry, in order. */
    private fun correlationsOf(events: List<DomainEvent>): List<String> =
        events.filterIsInstance<RunCorrelated>().map { it.correlationId.value }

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

        /** The eager DSL: a boolean parameter gates whether the plan declares a second stage. */
        val SCRIPT: String = """
            pipeline {
                parameters {
                    boolean("deploy", defaultValue = false)
                }
                stages {
                    stage("base") {
                        echo("base")
                    }
                    if (paramValue("deploy") == ParameterValue.Flag(true)) {
                        stage("deploy") {
                            echo("deploying")
                        }
                    }
                }
            }
        """.trimIndent()
    }

}
