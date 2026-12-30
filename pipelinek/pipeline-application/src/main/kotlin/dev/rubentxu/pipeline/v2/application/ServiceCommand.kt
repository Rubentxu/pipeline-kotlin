package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.durable.environment.EnvironmentConfiguration
import java.nio.file.Files
import java.nio.file.Path

/**
 * What the child does with the shared class archive of the distribution.
 *
 * Two facts could be told apart —the archive the launcher published and the
 * file this child writes— and told together they are a pair that no JVM
 * will start with: told to map an archive and to write one at the same time,
 * it refuses, on its stdout, where nobody reads it. So the pair is one
 * value with three shapes, and the shapes are the only combinations a
 * child may be given.
 */
internal sealed interface ArchiveRole {

    /** The child only maps the archive the launcher published. */
    data class Mapping(val archive: String) : ArchiveRole

    /**
     * The child writes the archive as it exits, and does not map it.
     *
     * The child writes to a file of its own and the supervisor renames it
     * over the shared archive: a reader that finds the archive half written
     * sees a JVM that refuses to start.
     */
    data class Training(val archive: Path) : ArchiveRole

    /** There is no archive: the child neither maps one nor writes one. */
    data object None : ArchiveRole

    companion object {

        /**
         * The role of one child, from the archive the launcher published
         * and the file this child was asked to write.
         *
         * The child that writes the archive does not map it: it is the
         * child that pays for building it — it reads the compiler from the
         * jar, like the children before the archive existed — and the
         * children that follow are the ones that read it.
         */
        fun resolve(sharedArchive: String?, trainingArchive: Path?): ArchiveRole = when {
            trainingArchive != null -> Training(trainingArchive)
            sharedArchive != null -> Mapping(sharedArchive)
            else -> None
        }
    }
}

/**
 * Where the child runs: in a workspace the admission resolved, or isolated
 * in the product's own scratch.
 */
internal sealed interface Placement {

    /** The run works in [workspace], the directory the admission resolved. */
    data class Workspace(val workspace: Path) : Placement

    /** The run has no workspace and works isolated. */
    data object Isolated : Placement

    companion object {

        /** The placement of [workspace], or [Isolated] when there is none. */
        fun of(workspace: Path?): Placement =
            if (workspace != null) Workspace(workspace) else Isolated
    }
}

/**
 * The facts, already read, that decide the argv of one child.
 *
 * Every value is either a path the admission resolved or a value the
 * operator declared: no configuration value and no broker token is among
 * them, by construction. The caller reads the facts, this value carries
 * them, and [ServiceCommand.argvFor] only decides.
 *
 * @property script the script the child runs.
 * @property placement where the child runs.
 * @property correlationId the token the service chose for the run.
 * @property policy what the operator declared about the runs: the store,
 *   the control root and whether a run may reach the network.
 * @property archiveRole what the child does with the shared archive.
 * @property runConfig the snapshot of the configuration of the run, or
 *   null when the run was given no configuration. It travels as a FILE:
 *   the argv is readable through `/proc/<pid>/cmdline`, and the
 *   configuration is a public channel whose values would be published to
 *   a wider audience than the one that asked for them. The option is
 *   absent when there is no configuration, because then the argv of the
 *   run is the argv it always was.
 * @property runInputs the snapshot of the parameter values of the run, or
 *   null when the run was given none. It travels as a file for the same
 *   reason the configuration does.
 * @property credentialBroker the directory of the credential broker of
 *   the run, or null when the run was given none. It travels as a
 *   DIRECTORY because the directory holds the socket of the broker and
 *   the file with the token of the session: the argv names the place, the
 *   token stays in a file the child reads once and deletes.
 * @property toolBroker the directory of the tool broker of the run, or
 *   null when the run was given none. It travels as a directory for the
 *   same reason the credential broker does.
 * @property stashImports the admitted stash import directories, in order;
 *   each travels as one `--stash-import`, and none when the request
 *   carried none.
 * @property environmentCatalogue the catalogue of reusable environments
 *   this service was configured with, or null when none was. It travels
 *   as a JVM property because the child resolves its `withEnvironment`
 *   references against the catalogue of the machine it runs on, and a
 *   property given to this process does not cross into the child by
 *   itself: the environment variable would, a system property would not.
 */
internal data class ServiceCommandInputs(
    val script: Path,
    val placement: Placement,
    val correlationId: String,
    val policy: ServiceRunPolicy,
    val archiveRole: ArchiveRole,
    val runConfig: Path? = null,
    val runInputs: Path? = null,
    val credentialBroker: Path? = null,
    val toolBroker: Path? = null,
    val stashImports: List<Path> = emptyList(),
    val environmentCatalogue: Path? = null,
)

/**
 * How the child process is launched.
 *
 * The three values are the ones the machine has, and they are a VALUE so
 * that a test can point them at something else: the supervisor does not
 * know how a JVM is invoked, it knows that a command is.
 *
 * @property sharedArchive the shared class archive the child may map, or null
 *   when there is none. It is the archive the distribution's own launcher uses
 *   for the command line, and the child maps the SAME one: a child that reads
 *   the Kotlin compiler from the jar instead of from the archive pays more than
 *   a second before the run starts, and the difference is not the run's work.
 *   The path is a VALUE and not a name the product writes: the launcher owns
 *   the archive, its name and its life, and it publishes the path it mapped.
 */
internal data class ServiceCommand(
    val javaBinary: String,
    val classpath: String,
    val mainClass: String,
    val sharedArchive: String? = null,
) {

    /**
     * The [ArchiveRole] of a child that trains the archive at
     * [trainingArchive], or only reads it when that is null.
     */
    fun archiveRoleFor(trainingArchive: Path?): ArchiveRole =
        ArchiveRole.resolve(sharedArchive, trainingArchive)

    /**
     * The argv of the child that runs [ServiceCommandInputs.script], decided
     * from [inputs] alone: nothing is read and nothing is launched here.
     *
     * ## Why this is a list and not a string
     *
     * Because it is handed to the operating system as a list: there is no
     * shell anywhere on the path, so no name the client controls can become
     * a shell word. Every value here is either a path the admission
     * resolved or a value the operator declared.
     *
     * ## Why the child runs in the script's own directory
     *
     * Because a script that reads a file next to itself has to find it
     * wherever the script is. The directory of the script is the one place
     * that is the same for every operator of the same script.
     *
     * ## Why the child is told to start a FRESH run
     *
     * Because a start over the socket is a request for a NEW run, and the
     * command line's default is the opposite: `run` reuses the last run of
     * the same definition, so that a second `run` continues the first one.
     * Two clients that ask the service for the same script are asking for
     * two runs, and the run that owns itself is the one that holds the
     * lease: a child that reused the identity of a live run found the run
     * already owned and died before it owned itself.
     *
     * The promise that a key means ONE run is the service's own, and it is
     * kept here in the file of the starts, not in the reuse rule of the
     * command line.
     *
     * ## Why the archive options come FIRST
     *
     * Because they are options of the JVM and not arguments of the product:
     * the child maps the shared classes the way the command line maps them,
     * and a child that reads the Kotlin compiler from the jar pays more than
     * a second before its run starts.
     */
    fun argvFor(inputs: ServiceCommandInputs): List<String> {
        val argv = mutableListOf(javaBinary)
        when (val role = inputs.archiveRole) {
            is ArchiveRole.Mapping -> argv += "-XX:SharedArchiveFile=${role.archive}"
            is ArchiveRole.Training -> argv += "-XX:ArchiveClassesAtExit=${role.archive}"
            ArchiveRole.None -> Unit
        }
        inputs.environmentCatalogue?.let {
            argv += "-D${EnvironmentConfiguration.CATALOGUE_PROPERTY}=$it"
        }
        argv += listOf(
            "-cp",
            classpath,
            mainClass,
            "run",
            "--db",
            inputs.policy.eventStore,
            "--control-root",
            inputs.policy.controlRoot,
            "--format",
            "jsonl",
            "--rerun",
            "--correlation-id",
            inputs.correlationId,
        )
        if (inputs.policy.allowNetwork) argv += "--allow-network"
        inputs.runConfig?.let { argv += listOf("--run-config", it.toString()) }
        inputs.runInputs?.let { argv += listOf("--run-inputs", it.toString()) }
        inputs.credentialBroker?.let { argv += listOf("--credential-broker", it.toString()) }
        inputs.toolBroker?.let { argv += listOf("--tool-broker", it.toString()) }
        inputs.stashImports.forEach { argv += listOf("--stash-import", it.toString()) }
        when (val placement = inputs.placement) {
            is Placement.Workspace -> argv += listOf("--workspace", placement.workspace.toString())
            Placement.Isolated -> argv += "--isolated"
        }
        argv += inputs.script.toString()
        return argv
    }

    internal companion object {

        /**
         * The variable the launcher publishes the shared class archive in.
         *
         * ## Why the launcher publishes it and the product does not look for it
         *
         * Because the launcher OWNS the archive: it writes it, it names it,
         * it decides when it is stale and it rewrites it when the jars
         * change. The product asked for a second name of the same file, and
         * the two names would drift apart the first time one of them changed.
         * So the launcher says which file it mapped, and the product reads
         * that answer.
         *
         * The name is written in the launcher too, and the two places are
         * bound by this sentence: the launcher of the distribution
         * (`pipeline-application/launcher/pipelinek`) exports it with this
         * name.
         */
        const val SHARED_ARCHIVE_ENV_VAR: String = "PIPELINEK_SHARED_ARCHIVE"

        /**
         * The shared class archive the children of a service may map, or null
         * when there is none.
         *
         * ## Why the file has to be READABLE and not only named
         *
         * Because the variable can name a file that is not there: the
         * launcher publishes the archive it mapped, and the file can be
         * removed afterwards, or the service can be started by something
         * else that left the variable behind. A child that maps an archive
         * that is not there starts a JVM that warns and carries on, and a
         * warning on the child's stderr is a line the operator has to read
         * for nothing.
         *
         * ## Why the file has to have SOMETHING in it
         *
         * Because an archive of no size is an archive that is not written
         * yet: the launcher creates the file before the JVM that fills it
         * exits, and a child that maps an empty archive maps nothing and
         * warns about it. A file with nothing in it is not an archive, and
         * the children that would map it pay the whole price of the classes
         * the archive was supposed to hold.
         *
         * @param env the environment of the service, read as a VALUE so that
         *   a test can say what the launcher published.
         */
        fun sharedArchiveOf(env: Map<String, String> = System.getenv()): String? {
            val named = env[SHARED_ARCHIVE_ENV_VAR]?.trim().orEmpty()
            if (named.isEmpty()) return null
            val file = Path.of(named)
            val usable = Files.isReadable(file) &&
                runCatching { Files.size(file) }.getOrDefault(0L) > 0L
            return if (usable) file.toAbsolutePath().toString() else null
        }
    }
}
