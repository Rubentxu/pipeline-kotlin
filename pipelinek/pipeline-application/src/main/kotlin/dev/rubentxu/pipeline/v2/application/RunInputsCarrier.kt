package dev.rubentxu.pipeline.v2.application

import java.nio.file.Files
import java.nio.file.Path

/**
 * The values a durable run was STARTED with, kept in the run's own carrier.
 *
 * ## Why the run's values are persisted beside the run
 *
 * Because a run that keeps its identity keeps its inputs. The plan is built while the script
 * is evaluated, from the values that run was given, and a run that is reached again by
 * `--resume` — or by any invocation that reuses its recorded run id — has to rebuild the SAME
 * plan. Reading the values of the NEW invocation would let a resume that carries no `--param`
 * silently drop a stage the journal already records, and a resume that carries another value
 * execute a stage the run never registered. Both are the same defect: an invocation deciding
 * the inputs of a run that already has them.
 *
 * ## What decides the values of a run
 *
 * The RUN decides them, and the invocation only proposes. When a run is opened fresh, the
 * invocation's values are recorded under its run id and are the run's values. When the run
 * already exists, the recorded values govern, and an invocation that delivers different ones
 * is refused BY NAME before any compilation, receipt or step of that invocation happens. A
 * run started before this record existed carries no record, and an invocation that tries to
 * give it values is refused for the same reason: a reused run keeps the parameters it was
 * started with.
 *
 * ## Why it is a FILE and not the journal
 *
 * Because the values are read BEFORE the plan is built and the plan decides which stages the
 * journal will ever carry. The record lives in the run's control root, beside the stashes and
 * the script cache that the run also owns, and it carries the same document the service writes
 * for its child: one shape, one reader ([RunInputsReader]).
 */
internal object RunInputsCarrier {

    /** The directory under the control root that holds the record of every run. */
    const val DIRECTORY: String = "run-inputs"

    /** The file that holds the record of [runId] under [controlDirRoot]. */
    fun pathOf(controlDirRoot: Path, runId: String): Path =
        controlDirRoot.resolve(DIRECTORY).resolve("$runId.json")

    /**
     * The values the run [runId] is built from.
     *
     * A fresh run records the values of the invocation that opened it; a reused run keeps the
     * values that were recorded for it, and an invocation whose values differ is refused.
     *
     * @param config the invocation that reached the run
     * @param controlDirRoot the control root the run owns its record in
     * @param runId the identity of the run
     * @param reused whether the run already had an identity before this invocation
     * @throws CommandRefused when a reused run is offered values that are not its own
     */
    fun resolve(
        config: CliFlags,
        controlDirRoot: Path,
        runId: String,
        reused: Boolean,
    ): Map<String, String> {
        val invocation = RunParameters.delivered(config)
        if (!reused) {
            record(controlDirRoot, runId, invocation)
            return invocation
        }
        return admittedFor(runId, recorded(controlDirRoot, runId), invocation)
    }

    /**
     * The values recorded for [runId], or null when the run carries no record.
     *
     * A record that cannot be read refuses the run: the reader fails closed, with the code of
     * an argument that was not understood.
     */
    fun recorded(controlDirRoot: Path, runId: String): Map<String, String>? {
        val file = pathOf(controlDirRoot, runId)
        if (!Files.isRegularFile(file)) return null
        return RunInputsReader.read(file.toString())
    }

    /**
     * The values a reused run is built from, or the refusal that names the parameters the
     * invocation delivers differently.
     *
     * An invocation that delivers NO value takes the values the run was started with: `--resume`
     * is spelled without parameters, and that is the resume that rebuilds the recorded plan. An
     * invocation that delivers values has to deliver the run's own: any name it adds, removes or
     * gives another value is refused by name, and the refusal never echoes a value.
     *
     * @param runId the identity of the run, named by the refusal
     * @param recorded the values the run was started with, or null when it carries no record
     * @param invocation the values the invocation delivers
     * @throws CommandRefused naming the parameters that differ, and never their values
     */
    fun admittedFor(
        runId: String,
        recorded: Map<String, String>?,
        invocation: Map<String, String>,
    ): Map<String, String> {
        val known = recorded ?: emptyMap()
        if (invocation.isEmpty()) return known
        val changed = (known.keys + invocation.keys)
            .filter { known[it] != invocation[it] }
            .sorted()
        if (changed.isEmpty()) return known
        val names = changed.joinToString(", ") { "`$it`" }
        val what = if (recorded == null) {
            "the run $runId carries no recorded parameters and this invocation delivers $names"
        } else {
            "the run $runId was started with other parameters: this invocation changes $names"
        }
        val message = "$what. A run that keeps its identity keeps the parameters it was " +
            "started with; --rerun starts a run with the values of this invocation."
        System.err.println("Error: $message")
        throw CommandRefused(CliExit.InvalidArgument(message = message))
    }

    /**
     * Records [delivered] as the values the run [runId] was started with.
     *
     * The record is written once, when the run is opened, and never rewritten by a later
     * invocation: a run's inputs are the ones it started with.
     */
    fun record(controlDirRoot: Path, runId: String, delivered: Map<String, String>) {
        val target = pathOf(controlDirRoot, runId)
        Files.createDirectories(checkNotNull(target.parent) { "the record has no directory" })
        writeRunInputsSnapshot(target, delivered)
    }
}
