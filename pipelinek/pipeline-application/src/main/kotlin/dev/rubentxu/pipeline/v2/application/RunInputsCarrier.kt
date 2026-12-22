package dev.rubentxu.pipeline.v2.application

import java.nio.file.Files
import java.nio.file.LinkOption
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
 * invocation's values are recorded under its run id BEFORE the run's identity is published,
 * and are the run's values: a crash before the publication leaves a record no run points
 * at, never a published run without its values, and the previously published run stays
 * the resumable one. The publication waits until the declaration has admitted those
 * values, because recording them and admitting them are different facts: a run that
 * was recorded but refused —or cut before its admission concluded— must never become
 * the run a resume selects. When the run already exists, the recorded
 * values govern, and an invocation that delivers different ones is refused BY NAME before
 * any compilation, receipt or step of that invocation happens.
 *
 * An absent record is NOT an empty set of values. A run whose stored identity is a legacy
 * one-line record provably predates this carrier and carries no record legitimately: it is
 * admitted with no values, and an invocation that tries to give it values is refused. Any
 * other run without its record —lost, or never written because the crash happened under the
 * old order— is refused by name too, because rebuilding it from nothing would let a changed
 * default in the script substitute the values the run was started with. A record that is
 * present but cannot be read refuses the run the same way, through [RunInputsReader].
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
     * The values a REUSED run [runId] is built from.
     *
     * The recorded values govern: an invocation that delivers nothing takes them, and one
     * that delivers others is refused by name. A run whose record is absent is admitted with
     * no values ONLY when [historical] says its stored identity is a legacy one-line record
     * that provably predates this carrier; any other absent record refuses the run, because
     * absence cannot be told from loss. A record that is present but is not a readable
     * regular file refuses the run as well, and a regular file the reader cannot read refuses
     * through [RunInputsReader]: absence, illegibility and an empty set of recorded values
     * are three different facts and are never rebuilt as one another.
     *
     * @param config the invocation that reached the run
     * @param controlDirRoot the control root the run owns its record in
     * @param runId the identity of the run
     * @param historical whether the run's stored identity is a legacy record that predates
     * this carrier, so carrying no record is legitimate for it
     * @throws CommandRefused when the record is absent or unreadable, or when the invocation
     * delivers values that are not the run's own
     */
    fun admitted(
        config: CliFlags,
        controlDirRoot: Path,
        runId: String,
        historical: Boolean,
    ): Map<String, String> {
        val invocation = RunParameters.delivered(config)
        val file = pathOf(controlDirRoot, runId)
        if (!Files.isRegularFile(file)) {
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                refuseUnreadable(runId, file)
            }
            if (!historical) {
                refuseMissing(runId, file)
            }
            return admittedFor(runId, null, invocation)
        }
        return admittedFor(runId, RunInputsReader.readRecorded(file), invocation)
    }

    /** Refuses a run whose record is absent: loss must not be rebuilt as an empty run. */
    private fun refuseMissing(runId: String, file: Path): Nothing {
        val message = "the run $runId carries no recorded parameters: the file '$file' is " +
            "absent, and an absent record cannot be told from a lost one. A run that keeps " +
            "its identity keeps the parameters it was started with; --rerun starts a run " +
            "with the values of this invocation."
        System.err.println("Error: $message")
        throw CommandRefused(CliExit.InvalidArgument(message = message))
    }

    /** Refuses a run whose record is present but is not a readable regular file. */
    private fun refuseUnreadable(runId: String, file: Path): Nothing {
        val message = "the recorded parameters of the run $runId could not be read: the " +
            "file '$file' is not a regular file. A run that keeps its identity keeps the " +
            "parameters it was started with; --rerun starts a run with the values of this " +
            "invocation."
        System.err.println("Error: $message")
        throw CommandRefused(CliExit.InvalidArgument(message = message))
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
        val known = recorded.orEmpty()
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
