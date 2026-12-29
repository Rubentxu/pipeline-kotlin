package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionResult
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.domain.durable.TaskStream
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.runtime.durable.environment.EnvironmentConfiguration
import dev.rubentxu.pipeline.v2.service.ServiceProviderReference
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * What a client asks the service to start.
 *
 * @property script the name of the script, inside the directory the operator admitted.
 * @property workspace the name of the workspace, or null for the product's own scratch.
 * @property idempotencyKey the label that makes a repeated request the same request.
 * @property configuration the name/value pairs the steps of the run will see, as the client
 *   sent them. They are RAW here: the rules are the supervisor's to apply, and the supervisor
 *   applies them before it claims the idempotency key.
 * @property parameters the values the client delivered for the parameters the pipeline
 *   declares, as the client sent them. They are RAW here too, and they are checked against
 *   the [parameterContract] before the idempotency key is claimed.
 * @property parameterContract the declaration the client knows the pipeline has. It travels
 *   because the service does not compile the script: describing it is compiling it, and
 *   compiling it is running the author's code inside the service.
 * @property configurationProvider the provider session the keys the request did not set itself
 *   are resolved through, or null when the request asks none. The values are never in the
 *   request: the service asks the provider for them at the start.
 * @property credentialProvider the name of the credential provider session of the client whose
 *   controller holds the credentials of the run, or null when the request names none. The
 *   credentials are never in the request: the run asks for each one when a step needs it.
 * @property stashes the names of the stash import directories the run is started with, inside
 *   the directory the operator admitted for workspaces. The child verifies and places them.
 * @property toolProvider the name of the tool provider session of the client whose controller
 *   holds the releases of the run, or null when the request names none. The descriptors are
 *   never in the request: the run asks for each tool when a scope needs it.
 * @property sensitiveParameters the names of the parameters whose values must not be
 *   persisted. They are NAMES only: the values they protect stay in [parameters] for the
 *   check, and are excluded from the snapshot the child is given, so no value the client
 *   declared sensitive rests on a disk in clear. Empty is the request that always was.
 */
internal data class ServiceStartRequest(
    val script: String,
    val workspace: String?,
    val idempotencyKey: String?,
    /**
     * The DIGEST of the credential that asked for this run.
     *
     * It is the digest and not the token, because the registry is a file
     * that outlives the request, and the file must not carry a secret. It
     * is also what makes the idempotency key a key OF A CLIENT: two
     * clients that choose the same word mean two different requests, and a
     * client that could read another client's run would be a hole in the
     * very boundary the credential draws.
     */
    val credentialDigest: String,
    val configuration: Map<String, String> = emptyMap(),
    val parameters: Map<String, String> = emptyMap(),
    val parameterContract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec> = emptyList(),
    val configurationProvider: ServiceProviderReference? = null,
    val credentialProvider: String? = null,
    val stashes: List<String> = emptyList(),
    val toolProvider: String? = null,
    val sensitiveParameters: List<String> = emptyList(),
) {

    /**
     * The request WITHOUT the values of its configuration.
     *
     * The generated one would render them, and a line of log that carried
     * them would publish them to whoever reads the log. The rules are the
     * supervisor's to apply, and the values are the client's own text.
     *
     * The same is true of the parameters' values, and for the same reason.
     */
    override fun toString(): String =
        "ServiceStartRequest(script=$script, workspace=$workspace, idempotencyKey=$idempotencyKey, " +
            "credentialDigest=$credentialDigest, configuration=${configuration.size} entries, " +
            "parameters=${parameters.size} values, provider=${configurationProvider?.provider}, " +
            "credentialProvider=$credentialProvider, stashes=$stashes, toolProvider=$toolProvider, " +
            "sensitiveParameters=${sensitiveParameters.size} names)"
}

/**
 * What the service decided about a request to start a run.
 *
 * Two shapes, and a caller has to act on both: the run started, and it did
 * not.
 */
/**
 * The provider bindings of a start, as the fingerprint reads them.
 *
 * Bundled because a fingerprint has one question per carrier —the configuration provider, the
 * credential provider, the tool provider, the stash imports— and the bindings are the answer
 * to that one question, not four arguments of the fingerprint.
 *
 * @property configurationProvider the configuration provider the request named.
 * @property credentialProvider the credential provider session the request named.
 * @property toolProvider the tool provider session the request named.
 * @property stashes the stash import names the request carried, in order.
 */
internal data class ProviderBindings(
    val configurationProvider: ServiceProviderReference? = null,
    val credentialProvider: String? = null,
    val toolProvider: String? = null,
    val stashes: List<String> = emptyList(),
)

internal sealed interface ServiceStartOutcome {

    /**
     * The run started and it owns itself.
     *
     * @property runId the identity of the run, the one `run.state` understands.
     * @property correlationId the token the service chose and passed to the run.
     * @property ownerId the authority that holds the run's lease.
     * @property startedAtMs when the run took its ownership.
     */
    data class Accepted(
        val runId: String,
        val correlationId: String,
        val ownerId: String,
        val startedAtMs: Long,
        /**
         * The configuration the run WILL HAVE.
         *
         * It is the configuration of the REQUEST that is being answered,
         * and not a copy of something the service remembered: the
         * fingerprint of a request covers the configuration, so a request
         * that repeats a key with another configuration is refused before
         * this point, and the configuration of the answer is therefore
         * always the configuration of the run that is answered.
         */
        val configuration: RunConfiguration = RunConfiguration.EMPTY,
        /**
         * The parameter values the run WILL HAVE.
         *
         * They are the DELIVERED ones —the values the client sent— and not the
         * effective ones, because the effective ones are the delivered plus the
         * defaults of the SCRIPT's own declaration, and the script's
         * declaration is not the service's to know: describing it is compiling
         * it, and compiling it is running the author's code inside the service.
         *
         * They are the configuration's twin: the answer echoes what the client
         * delivered, so a service that does not know the field ignores it in
         * silence and starts the run without the values, and the client that
         * sent them has to be able to tell the two apart.
         */
        val parameters: Map<String, String> = emptyMap(),
        /**
         * The stash imports the run WAS STARTED WITH, by name: the echo that lets a client
         * tell a service that placed them from one that ignored the field.
         */
        val stashes: List<String> = emptyList(),
        /**
         * The tool provider the run WAS STARTED WITH, by name: the echo that lets a client
         * tell a service that bound its tools to the controller from one that ignored the
         * field and would resolve them locally.
         */
        val toolProvider: String? = null,
    ) : ServiceStartOutcome

    /** The run did not start, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : ServiceStartOutcome
}

/**
 * The door the service opens to start a run.
 *
 * It is a seam because the operations that answer a request must not know
 * HOW a run is started: they ask, and they get an answer or a refusal.
 */
internal interface ServiceRunStarter {

    /** Starts the run [request] asks for. */
    fun start(request: ServiceStartRequest): ServiceStartOutcome
}

/**
 * The door the service opens to END a run.
 *
 * ## Why this is a separate door
 *
 * Because a cancellation has TWO owners and they are not the same one: the
 * supervisor owns the PROCESS —it launched the child and only it can end
 * it— and the control port owns the durable FACT. The one that ends a
 * process is not the one that writes a terminal, so it is its own port, and
 * the cancellation asks both.
 *
 * ## What the answer means
 *
 * Whether there WAS a child to end. A run this service does not supervise
 * has no process here, and the closing of such a run is the port's business
 * alone.
 */
internal interface ServiceRunEnder {

    /**
     * Ends the child that runs [runId], and says whether there was one.
     */
    fun end(runId: String): Boolean
}

/**
 * What the operator declared about the runs this service supervises.
 *
 * @property eventStore the path of the store the service reads, and the run writes.
 * @property controlRoot the path of the control root the service reads, and the run writes.
 * @property deadlineMillis how long a supervised run may live.
 * @property allowNetwork whether a supervised run may reach the network.
 */
internal data class ServiceRunPolicy(
    val eventStore: String,
    val controlRoot: String,
    val deadlineMillis: Long,
    val allowNetwork: Boolean,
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
internal data class ServiceRunCommand(
    val javaBinary: String,
    val classpath: String,
    val mainClass: String,
    val sharedArchive: String? = null,
) {

    /**
     * The argv of the child that runs [script].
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
     * ## Why the configuration travels in a FILE and not in the argv
     *
     * Because the argv of a process is readable by any user of the machine
     * through `/proc/<pid>/cmdline`, and the configuration is a PUBLIC
     * channel: its values are in the environment of the steps of the run.
     * Putting them in the argv as well would publish them to a wider
     * audience than the one that asked for them. The argv carries the PATH
     * of the snapshot, which is a path inside the service's own directory.
     *
     * ## Why the option is ABSENT when there is no configuration
     *
     * Because the argv of a run that was given nothing is the argv it
     * always was: no option, no snapshot, and the behaviour of the run is
     * the behaviour it always had.
     *
     * ## Why the credential broker travels as a DIRECTORY
     *
     * Because the directory holds the socket of the broker and the file with
     * the token of the session, and the argv is readable through
     * `/proc/<pid>/cmdline`: the argv names the place, the token stays in a
     * file the child reads once and deletes. The option is absent when the
     * service has no broker for the run, as for the snapshots.
     *
     * ## Why the archive options come FIRST
     *
     * Because they are options of the JVM and not arguments of the product:
     * the child maps the shared classes the way the command line maps them,
     * and a child that reads the Kotlin compiler from the jar pays more than
     * a second before its run starts.
     *
     * @param trainingArchive the file the child writes the archive to when it
     *   is the one that trains it, or null when it only reads it. The child
     *   writes to a file of its own and the supervisor renames it over the
     *   archive: a reader that finds the archive half written sees a JVM
     *   that refuses to start.
     * @param stashImports the admitted stash import directories, in order; each travels as one
     *   `--stash-import` and none when the request carried none.
     * @param toolBroker the directory of the tool broker of the run, or null when the run was
     *   given none. It travels as a directory for the same reason the credential broker does:
     *   the argv names the place, the token stays in a file the child reads once and deletes.
     * @param environmentCatalogue the catalogue of reusable environments this service was
     *   configured with, or null when none was. It travels as a JVM property because the child
     *   resolves its `withEnvironment` references against the catalogue of the machine it runs
     *   on, and a property given to this process does not cross into the child by itself: the
     *   environment variable would, a system property would not.
     */
    // Every parameter is one option of the child's argv, named and read once; grouping them
    // would hide which option each one becomes.
    @Suppress("LongParameterList")
    fun argvFor(
        script: Path,
        workspace: Path?,
        correlationId: String,
        policy: ServiceRunPolicy,
        runConfig: Path? = null,
        runInputs: Path? = null,
        credentialBroker: Path? = null,
        trainingArchive: Path? = null,
        stashImports: List<Path> = emptyList(),
        toolBroker: Path? = null,
        environmentCatalogue: Path? = null,
    ): List<String> {
        val argv = mutableListOf(javaBinary)
        // The JVM REFUSES to start when it is told to map an archive and to
        // write one at the same time ("-XX:ArchiveClassesAtExit is
        // unsupported when a dynamic CDS archive is specified in
        // -XX:SharedArchiveFile"), and it says so on its stdout, where
        // nobody reads it: the child dies with a code and no reason. So the
        // child that WRITES the archive does not map it. It is the child that
        // pays for building it — it reads the compiler from the jar, like the
        // children before the archive existed — and the children that follow
        // are the ones that read it.
        if (trainingArchive == null) {
            sharedArchive?.let { argv += "-XX:SharedArchiveFile=$it" }
        }
        trainingArchive?.let { argv += "-XX:ArchiveClassesAtExit=$it" }
        environmentCatalogue?.let {
            argv += "-D${EnvironmentConfiguration.CATALOGUE_PROPERTY}=$it"
        }
        argv += listOf(
            "-cp",
            classpath,
            mainClass,
            "run",
            "--db",
            policy.eventStore,
            "--control-root",
            policy.controlRoot,
            "--format",
            "jsonl",
            "--rerun",
            "--correlation-id",
            correlationId,
        )
        if (policy.allowNetwork) argv += "--allow-network"
        runConfig?.let { argv += listOf("--run-config", it.toString()) }
        runInputs?.let { argv += listOf("--run-inputs", it.toString()) }
        credentialBroker?.let { argv += listOf("--credential-broker", it.toString()) }
        toolBroker?.let { argv += listOf("--tool-broker", it.toString()) }
        stashImports.forEach { argv += listOf("--stash-import", it.toString()) }
        if (workspace != null) {
            argv += listOf("--workspace", workspace.toString())
        } else {
            argv += "--isolated"
        }
        argv += script.toString()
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

/**
 * The budgets of the supervisor.
 *
 * @property maxSupervisedRuns how many children the service watches at once.
 * @property startDeadlineMillis how long the service waits for a child to own itself.
 */
internal data class ServiceStartLimits(
    val maxSupervisedRuns: Int = 4,
    val startDeadlineMillis: Long = 30_000L,
)

/**
 * The collaborators the service MAY have.
 *
 * ## Why they travel together
 *
 * Because they are the doors the service opens only when the operator's
 * declaration asks for them: a service that grants no credential opens no
 * broker, a service with no configuration provider asks no controller, and a
 * service that was not started with credential sessions exposes none. Three
 * parameters that are absent together are one thing that is present or
 * absent.
 *
 * @property brokers the factory that opens the credential broker of a run.
 * @property configurations the resolver that asks a controller for the values of a
 *   configuration the request did not carry.
 * @property credentialSessions the sessions a controller registers its credentials in.
 * @property toolSessions the sessions a controller registers its tool releases in.
 * @property brokersRoot below which a lease with no factory still opens its tool broker; the
 *   factory carries the same root when there is one, and a run that names a tool provider
 *   needs one of the two.
 */
internal data class ServiceCollaborators(
    val brokers: RunBrokerFactory? = null,
    val configurations: ConfigurationResolver? = null,
    val credentialSessions: CredentialProviderSessions? = null,
    val toolSessions: ToolProviderSessions? = null,
    val brokersRoot: Path? = null,
)

/**
 * The supervisor of the runs this service starts.
 *
 * ## What it owns
 *
 * One child process per run, launched through the port that already exists
 * for launching processes ([DurableTaskRuntime]), watched until it owns
 * itself, and then left alone: the run does not belong to the request that
 * asked for it.
 *
 * ## Why the child is a PROCESS and not a thread
 *
 * Because the run writes in the same store the service reads, and because a
 * run that lives in the service's JVM dies with the service. A child is the
 * only shape in which a run can outlive the request that asked for it.
 *
 * ## Why the answer waits for the receipt
 *
 * Because the receipt is the evidence of ownership: the child takes its
 * lease BEFORE it prints it, and a client that is told "started" before
 * that has been told about a run that may not exist. The answer therefore
 * carries the run's own identity, and the run keeps going after it.
 *
 * ## What the supervisor does NOT do
 *
 * It does not decide the outcome of a run, and it does not keep the run's
 * facts: those live in the store and in the control root, and the service
 * reads them from there like it reads every other run.
 *
 * ## The broker of a run
 *
 * When the service holds credential [brokers], every run it starts gets its
 * own broker BEFORE the child is launched, with the grants of the client that
 * asked for the run, and loses it when the child is over, whatever way the run
 * ended. A run that never started leaves no broker behind.
 */

/** Slice of a state wait, and how many slices it may take before declaring itself unmet. */
private const val STATE_SLICE_MILLIS: Long = 25L
private const val MAX_STATE_SLICES: Int = 400

/**
 * How many cleanup diagnoses the supervisor retains for a reader to ask after.
 *
 * The retention is a ring: a diagnosis that arrives at a full log takes the
 * place of the oldest retained one, and how many diagnoses were thus
 * discarded is counted beside them, so an unbounded service life cannot turn
 * the diagnosis of its closings into an unbounded memory.
 */
private const val MAX_CLEANUP_FAILURE_DIAGNOSES: Int = 64

/**
 * Waits in slices on [monitor] for [reached], judging it under the monitor, up to
 * the slice bound. False when the bound runs out first, so a wait on a state that
 * never arrives fails instead of hanging.
 */
private fun awaitMonitorState(monitor: Any, reached: () -> Boolean): Boolean {
    synchronized(monitor) {
        var waits = 0
        while (!reached() && waits < MAX_STATE_SLICES) {
            (monitor as Object).wait(STATE_SLICE_MILLIS)
            waits++
        }
        return reached()
    }
}

internal class ServiceRunSupervisor(
    private val admission: ServiceStartAdmission,
    private val runPolicy: ServiceRunPolicy,
    private val command: ServiceRunCommand,
    private val port: DurableTaskRuntime,
    private val registry: ServiceStartRegistry,
    private val limits: ServiceStartLimits,
    private val supervisionRoot: Path,
    private val collaborators: ServiceCollaborators = ServiceCollaborators(),
    /**
     * The door that closes a run whose child ended without a terminal.
     *
     * It is a VALUE and not a call into the store, because the store the run
     * writes is the store of the SUBSTRATE, and a supervisor that opened it
     * for itself would hold a writer against every run that starts next. The
     * door opens the writing lane only when a child has just died, and closes
     * it right after the fact is durable.
     */
    private val closer: SupervisedRunCloser =
        EventStoreSupervisedRunCloser(
            runPolicy.eventStore,
            SystemClock(),
            OutputPlaneSupervisedRunOutputSealer(Path.of(runPolicy.controlRoot)),
        ),
    /**
     * Where a cleanup failure absorbed while closing a run is told.
     *
     * One diagnosis per absorbed failure: the closing step that failed and
     * the KIND of failure, never its message. Every diagnosis is also kept
     * in the bounded retention of [cleanupDiagnosis] whether or not a sink
     * was given, so the fact is readable after the closing that absorbed
     * it — the oldest retained diagnoses make room for newer ones, and how
     * many were discarded is counted beside them. A sink that itself fails
     * is absorbed the same way: it must not skip the steps behind it.
     */
    private val onCleanupFailure: (CleanupFailure) -> Unit = {},
    /**
     * How long a stop waits, IN TOTAL, for every child thread to end.
     *
     * The budget is shared by all the children: waiting for the first one
     * spends the same budget the others still have, so a stop with four
     * children takes this long and not four times this long. It is a VALUE
     * so that a test can hold a smaller one and a blocked child can be
     * made to exceed it without waiting for the real budget.
     */
    private val shutdownWaitMillis: Long = SHUTDOWN_WAIT_MILLIS,
    /**
     * The monotonic clock the shutdown budget is measured with.
     *
     * Monotonic because the budget measures an ELAPSED time: a wall clock
     * that jumps backwards would hand the budget back, and one that jumps
     * forwards would steal it. It is a VALUE so that a test can advance it
     * by hand and spend the whole budget before the first child is joined.
     */
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : ServiceRunStarter, ServiceRunEnder, AutoCloseable {

    init {
        require(shutdownWaitMillis >= 0L) { "the shutdown wait cannot be negative" }
    }

    /** The children this service is watching right now. */
    private val liveRuns = AtomicInteger(0)

    /** The monitor the state waits below sleep on, in slices. */
    private val stateMonitor = Any()

    /** The jobs of the children, so that a stop can end them. */
    private val liveJobs = ConcurrentHashMap.newKeySet<Job>()

    /** The threads of the children, so that a stop can WAIT for them. */
    private val liveThreads = ConcurrentHashMap.newKeySet<Thread>()

    /**
     * The lock that serializes two stops arriving at once.
     *
     * A stop can be asked for from the shutdown hook and from the end of
     * the verb at the same time. Without the lock, both would cancel the
     * jobs and join the same threads against two budgets computed apart;
     * with it, the second stop waits for the first and then reads the
     * state the first left behind.
     */
    private val closeLock = Any()

    /**
     * Where the admission stands: open, closing or closed.
     *
     * A start reserves its place while the supervisor is open and is
     * revoked at the launch gate when it is not; a closing moves the
     * supervisor open to closing before it joins anything, and the last
     * accepted work to end moves it closing to closed.
     */
    private enum class Lifecycle {
        Open,
        Closing,
        Closed,
    }

    /**
     * The lock that guards [lifecycle] and [startupReservations].
     *
     * It is held only for the bookkeeping —take or give back a reservation,
     * move the lifecycle, register a thread about to be started— and never
     * for the preparation, the joins or the closing of a broker: waiting
     * on IO under it would hold every start and every closing behind one
     * slow preparation.
     */
    private val lifecycleLock = Any()

    /** Where the admission stands. Guarded by [lifecycleLock]. */
    private var lifecycle = Lifecycle.Open

    /**
     * The starts in flight that have taken no child thread yet.
     *
     * A reservation is taken before the preparation starts and given back
     * in exactly one of two places: when the child thread takes the launch,
     * or when the start ends without one. Guarded by [lifecycleLock].
     */
    private var startupReservations = 0

    /**
     * Whoever must be told, once, that the last accepted work drained.
     *
     * A guest, like the observation sink: its failure changes nothing that
     * was already settled, and the telling happens outside [lifecycleLock].
     */
    @Volatile
    private var onDrained: () -> Unit = {}

    /**
     * The children this service watches, by the RUN's own id.
     *
     * The index is by the id the CHILD minted, and not by the id of the
     * supervision, because the id the client knows is the run's: a client
     * that asks to cancel a run names the run, and the service has to be
     * able to find the child that runs it.
     *
     * The index is filled when the receipt arrives —that is the moment the
     * service learns the run's id— and it is emptied when the child ends.
     */
    private val supervised = ConcurrentHashMap<String, Supervision>()

    /**
     * How many supervised runs are alive right now.
     *
     * It is the state of the budget, and it is readable so that a test can
     * tell a budget that gives its slot back from one that leaks it: a
     * counter that is only observable through its effect is a counter whose
     * leak no test can see.
     */
    internal fun supervisedRunsInFlight(): Int = liveRuns.get()

    /**
     * Whether a child thread is still alive.
     *
     * The answer is read from the threads themselves and not from the
     * index: a child whose thread has ended is gone even if its closing
     * steps have not run yet, and a child whose thread lives has not
     * ended, whatever a stop already asked for. Whoever closes the store
     * of the service asks this first, because a watcher thread that lives
     * may still write the terminal of its run there.
     */
    internal fun hasLiveSupervisedChildren(): Boolean = liveThreads.any { it.isAlive }

    /**
     * Whether a start is still in flight before its child thread exists.
     *
     * Such a start may still turn into a child that writes, so whoever
     * closes the store asks this beside [hasLiveSupervisedChildren]: a
     * closing supervisor revokes the reservation at its launch gate, and
     * only a reservation still counted here gets to decide whether the
     * store may be released yet.
     */
    internal fun hasPendingStartup(): Boolean = synchronized(lifecycleLock) { startupReservations > 0 }

    /**
     * Registers [action] as the one told when the last accepted work drains.
     *
     * The drain is told exactly once, by whichever thread ends it: the
     * closing that finds nothing left, the child thread that ends last, or
     * the reservation that is revoked last. Registering again replaces the
     * earlier telling: a supervisor belongs to one composition.
     *
     * @param action what the drain releases.
     */
    internal fun whenDrained(action: () -> Unit) {
        onDrained = action
    }

    /**
     * Takes a startup reservation, or says the admission is not open.
     *
     * The reservation is held across the whole preparation, which is IO and
     * takes its time: a closing that begins meanwhile finds the start
     * counted here and revokes it at the launch gate instead of missing it.
     */
    private fun reserveStartup(): StartupReservation? = synchronized(lifecycleLock) {
        if (lifecycle != Lifecycle.Open) {
            null
        } else {
            startupReservations++
            StartupReservation()
        }
    }

    /**
     * Tells the drain when this closing has nothing accepted left.
     *
     * The move to closed happens under [lifecycleLock] —only the thread
     * that moves it tells— and the telling itself happens outside the lock,
     * because the guest may do IO: holding the lock across it would block
     * every reservation behind the guest's work.
     */
    private fun fireOnDrainedIfDrained() {
        val drained = synchronized(lifecycleLock) {
            if (lifecycle == Lifecycle.Closing &&
                startupReservations == 0 &&
                liveThreads.none { it.isAlive }
            ) {
                lifecycle = Lifecycle.Closed
                true
            } else {
                false
            }
        }
        if (drained) {
            try {
                onDrained()
            } catch (_: Exception) {
                // The drain was already told here; a guest that cannot take
                // the telling does not unsettle it.
            }
        }
    }

    /**
     * One start's hold on the admission, given back exactly once.
     *
     * Giving it back wakes a closing that is waiting for the drain: the
     * reservation count is the fact that wait judges under [lifecycleLock].
     */
    private inner class StartupReservation {

        /** Whether this reservation was already given back. */
        private val released = AtomicBoolean(false)

        /** Gives the reservation back, once, and tells the drain if it was the last. */
        fun release() {
            if (!released.compareAndSet(false, true)) return
            synchronized(lifecycleLock) {
                if (startupReservations > 0) startupReservations--
                (lifecycleLock as Object).notifyAll()
            }
            fireOnDrainedIfDrained()
        }
    }

    /**
     * The cleanup failures absorbed while closing the runs of this service,
     * in the order they were absorbed.
     *
     * A closing that absorbed a failure used to leave no trace of it:
     * trying to close and closing well were indistinguishable. This log is
     * the trace — kept whether or not a sink was given, so a reader can ask
     * afterwards what the closing absorbed. It holds no messages: only the
     * step that failed and the kind of failure. The retention is bounded:
     * at most [MAX_CLEANUP_FAILURE_DIAGNOSES] diagnoses are retained, the
     * newest ones; every diagnosis that made room for a newer one is
     * counted by [CleanupDiagnosis.discarded] instead of being kept.
     */
    private val cleanupFailureLog = CleanupFailureLog(MAX_CLEANUP_FAILURE_DIAGNOSES, onCleanupFailure)

    /**
     * The cleanup diagnosis of this service: the failures retained for a
     * reader to ask after, and how many newer failures made them room.
     *
     * One snapshot under one lock, so the retained list and the discard
     * count a reader sees together are the two halves of one fact: nothing
     * recorded is in neither, and nothing is counted twice.
     */
    internal fun cleanupDiagnosis(): CleanupDiagnosis = cleanupFailureLog.snapshot()

    /**
     * Keeps [failure] and tells it to the sink.
     *
     * The keeping comes first, so the diagnosis survives a sink that
     * cannot take it; the sink's own failure is absorbed by the log for
     * the same reason the failure it reports was: neither may skip the
     * closing steps behind this one.
     */
    private fun recordCleanupFailure(failure: CleanupFailure) {
        cleanupFailureLog.record(failure)
    }

    /**
     * The lock that guards the state of the archive.
     *
     * The state is two facts --whether a child is training the archive, and
     * whether the archive is already trained-- and they are read TOGETHER: a
     * child that asks for the archive while another one is training it has to
     * be told that it only reads it, and the answer is the same whether the
     * training is over or not.
     */
    private val archiveLock = Any()

    /**
     * Whether a child is writing the shared class archive right now.
     *
     * ## Why only ONE child writes it
     *
     * Because the archive is a hundred megabytes and the child that writes it
     * pays for the write: a service with four children training at once would
     * write four archives to learn one thing.
     *
     * ## Why a child that fails does not close the door forever
     *
     * Because the flag is about the TRAINING and not about the archive: a
     * child that died before writing the archive leaves the archive as it
     * was, and the next child is free to train it. The archive is a cache,
     * and a cache that nobody fills is a slow start, not a broken service.
     */
    private var archiveTraining = false

    /**
     * Whether the shared class archive was published.
     *
     * It is the fact that ends the training: once the archive holds the
     * classes the children need, no child writes it again.
     */
    private var archiveTrained = false

    /**
     * Whether the archive of the distribution is already trained.
     *
     * The fact is here for the rows that wait for the training to be over:
     * the archive is published a moment BEFORE this flag is set, and a row
     * that read the file and started a run in that window would ask a child
     * to train an archive that is already trained.
     */
    internal val archiveIsTrained: Boolean
        get() = synchronized(archiveLock) { archiveTrained }

    /**
     * The preparation of every start this supervisor launches.
     *
     * It ends where the child begins: the slot is taken here, between its
     * two halves, and given back here on a failure of the second half. The
     * training archive keeps its decision here, with the state the
     * supervision publishes from, and preparation only asks for its file.
     */
    private val preparation = ServiceStartPreparation(
        admission = admission,
        registry = registry,
        collaborators = collaborators,
        command = command,
        runPolicy = runPolicy,
        limits = limits,
        supervisionRoot = supervisionRoot,
        trainingArchiveFor = { supervisionId -> trainingArchiveFor(supervisionId) },
    )

    /**
     * Waits until no supervised run is in flight, in slices. False when the bound
     * of slices runs out first, so a wait on a state that never arrives fails
     * instead of hanging.
     */
    internal fun awaitNoSupervisedRunInFlight(): Boolean =
        awaitMonitorState(stateMonitor) { liveRuns.get() == 0 }

    /**
     * Waits until the archive is trained. The flag is set after the archive is
     * published, so the file already holds what the training child wrote.
     * False when the bound of slices runs out first.
     */
    internal fun awaitArchiveTrained(): Boolean = awaitMonitorState(archiveLock) { archiveTrained }

    /**
     * Waits until the training episode is over: the archive published, or the
     * child gone and its file removed. False when the bound of slices runs out.
     */
    internal fun awaitArchiveTrainingSettled(): Boolean = awaitMonitorState(archiveLock) { !archiveTraining }

    /**
     * Starts the run [request] asks for.
     *
     * The preparation —checks, claim, admission, provider resolution, and
     * after a slot of the budget is taken, directory, snapshots, broker and
     * argv— is [ServiceStartPreparation]'s, and its order is the contract
     * there. What stays here is the supervision proper: taking the slot,
     * launching the child in its thread, and believing the receipt that
     * proves the run owns itself.
     *
     * ## What the answer proves
     *
     * That a run EXISTS and OWNS ITSELF: the child took its lease and
     * printed the receipt that says so, and the receipt carries the
     * correlation this request gave it. A receipt that belongs to another
     * request is not evidence of anything, and it is refused.
     */
    override fun start(request: ServiceStartRequest): ServiceStartOutcome {
        val reservation = reserveStartup() ?: return ServiceStartOutcome.Refused(
            ServiceRefusal.RunStartRefused(
                "the-service-is-closing",
                "the service is stopping; the run was not started",
            ),
        )
        try {
            return startReserved(request, reservation)
        } finally {
            reservation.release()
        }
    }

    /**
     * The start proper, under a [reservation] the admission already took.
     *
     * The reservation is given back by [start] on every path that ends
     * without a child, and by [launchChild] at the transfer when the child
     * thread takes the launch: never twice, and never while a closing
     * still has to account for this start.
     */
    private fun startReserved(
        request: ServiceStartRequest,
        reservation: StartupReservation,
    ): ServiceStartOutcome {
        val prepared = when (val outcome = preparation.prepare(request)) {
            is ServiceStartPreparation.PreparationOutcome.Answered -> return outcome.outcome
            is ServiceStartPreparation.PreparationOutcome.Ready -> outcome.prepared
        }
        if (!takeSlot()) {
            if (prepared.key != null) registry.fail(prepared.key, ServiceRefusal.TooManySupervisedRuns)
            return ServiceStartOutcome.Refused(ServiceRefusal.TooManySupervisedRuns)
        }
        // From here the launch has an owner: the slot taken above, the broker
        // preparation may open and the claim the key carries are settled
        // through this ownership alone, exactly once each, by whichever path
        // closes the launch first.
        val ownership = LaunchOwnership(
            key = prepared.key,
            failClaimOf = { claimKey, refusal -> registry.fail(claimKey, refusal) },
            completeClaimOf = { claimKey, record -> registry.complete(claimKey, record) },
            releaseSlotOf = { liveRuns.decrementAndGet() },
            closeLeaseOf = { lease -> preparation.closeLease(lease) },
            onCleanupFailure = { failure -> recordCleanupFailure(failure) },
        )
        return when (val outcome = preparation.prepareLaunch(prepared, ownership)) {
            is ServiceStartPreparation.LaunchOutcome.Refused -> outcome.outcome
            is ServiceStartPreparation.LaunchOutcome.Prepared -> launchChild(outcome.launch, ownership, reservation)
        }
    }

    /**
     * Launches the prepared child and waits for it to own itself.
     *
     * ## Why the wait is here and not in the caller
     *
     * Because the answer of a start is the receipt of the child, and the
     * receipt arrives after the child took its lease. The preparation has
     * already decided that the request is admitted, that a slot was taken
     * and that directory, snapshots, broker and argv are made: from here on,
     * the only question is what the child said.
     */
    private fun launchChild(
        launch: ServiceStartPreparation.PreparedLaunch,
        ownership: LaunchOwnership,
        reservation: StartupReservation,
    ): ServiceStartOutcome {
        val prepared = launch.prepared
        val digest = prepared.digest
        val correlationId = prepared.correlationId
        val configuration = prepared.configuration
        val delivered = prepared.delivered
        val training = launch.training
        val watcher = launch.watcher
        val supervisionId = launch.supervisionId
        val job = Job()
        val supervision = Supervision(job)
        val thread = Thread(
            { superviseChild(job, watcher, supervision, launch.taskRequest, training, ownership) },
            "pipelinek-supervisor-$supervisionId",
        )
        supervision.thread = thread
        thread.isDaemon = true
        // The launch gate: registering the thread and starting it is one
        // step under the lifecycle lock, so a closing either finds this
        // thread in the set it joins, or finds the admission already
        // closing and this reservation is revoked here instead. Starting
        // a thread is not IO the lock has to wait on; everything behind
        // it —the broker, the slot, the key— is settled outside the lock.
        var revokedByClosing = false
        var launchFailure: Exception? = null
        synchronized(lifecycleLock) {
            if (lifecycle != Lifecycle.Open) {
                revokedByClosing = true
            } else {
                liveJobs.add(job)
                liveThreads.add(thread)
                try {
                    thread.start()
                } catch (failure: Exception) {
                    launchFailure = failure
                    try {
                        liveJobs.remove(job)
                        liveThreads.remove(thread)
                    } catch (_: Exception) {
                        // Nothing to undo is not a reason to skip the ownership.
                    }
                }
            }
        }
        if (revokedByClosing) {
            // The thread never ran, so nobody else will close the broker:
            // the ownership gives the broker, the slot and the key back,
            // each exactly once, and the caller gives the reservation back.
            val refusal = ServiceRefusal.RunStartRefused(
                "the-service-is-closing",
                "the service stopped while the run was starting",
            )
            ownership.failBeforeTransfer(refusal)
            return ServiceStartOutcome.Refused(refusal)
        }
        launchFailure?.let { failure ->
            // The thread never ran, so nobody else will close the broker:
            // the ownership gives the broker, the slot and the key back,
            // each exactly once, and the registration was undone above.
            val refusal = ServiceRefusal.RunStartRefused(
                "the-child-could-not-be-launched",
                failure.message ?: "the run's process could not be started",
            )
            ownership.failBeforeTransfer(refusal)
            return ServiceStartOutcome.Refused(refusal)
        }
        // The thread is running, and its finally is the one that gives the
        // broker and the slot back when the child is over. From here the
        // ownership only settles the claim: completed by the receipt, or
        // failed by the paths below.
        ownership.transferToChild()
        // The child thread is registered and running: the reservation has
        // become a live child, so it is given back here and the caller
        // does not count this start twice.
        reservation.release()

        val waited = try {
            watcher.await(limits.startDeadlineMillis)
        } catch (interrupted: InterruptedException) {
            // The thread that waits was interrupted, which happens when the
            // service is stopping. An interruption is NOT an answer, and an
            // answer that never arrives reads as a closed connection: the
            // request is refused with a name, the key is released, and the
            // child is stopped through the port.
            Thread.currentThread().interrupt()
            job.cancel()
            val refusal = ServiceRefusal.RunStartRefused(
                "the-start-was-interrupted",
                "the service stopped while the run was starting",
            )
            ownership.failClaim(refusal)
            return ServiceStartOutcome.Refused(refusal)
        } catch (failure: Exception) {
            // The wait itself failed without answering. The child thread
            // owns the launch from the transfer on, so the slot and the
            // broker are still that thread's to give back: what this path
            // owes is stopping the child through the port, failing the
            // claim with the first cause, and a refusal that names it —
            // never an exception that leaves the claim taken forever.
            job.cancel()
            val refusal = ServiceRefusal.RunStartRefused(
                "the-child-could-not-be-launched",
                failure.message ?: "the run's process could not be started",
            )
            ownership.failClaim(refusal)
            return ServiceStartOutcome.Refused(refusal)
        }

        return when (waited) {
            is LaunchWatcher.Wait.Receipt -> {
                when (val receipt = waited.receipt) {
                    is ServiceLaunchReceipt.Refused -> {
                        // The child is stopped through the PORT, exactly as in
                        // the deadline below: a run that will not own itself
                        // must not keep a slot of the budget nor run on with
                        // nobody waiting for it.
                        job.cancel()
                        val refusal = ServiceRefusal.RunStartRefused(
                            "the-run-refused",
                            "the run refused to start; the operator's log says why",
                        )
                        ownership.failClaim(refusal)
                        return ServiceStartOutcome.Refused(refusal)
                    }

                    ServiceLaunchReceipt.Invalid -> {
                        // A receipt that is not one the producer writes proves
                        // nothing about a launch: the child is stopped through
                        // the port, exactly as a refusal stops it, and the
                        // claim is failed with this cause and no other.
                        job.cancel()
                        val refusal = ServiceRefusal.RunStartRefused(
                            "the-receipt-is-invalid",
                            "the receipt of the launch is not one the producer writes; " +
                                "the operator's log says why",
                        )
                        ownership.failClaim(refusal)
                        return ServiceStartOutcome.Refused(refusal)
                    }

                    is ServiceLaunchReceipt.Launched -> {
                        val launched = receipt
                        if (launched.correlationId != correlationId) {
                            job.cancel()
                            val refusal = ServiceRefusal.RunStartRefused(
                                "the-receipt-is-not-ours",
                                "the receipt of the launch belongs to another request; " +
                                    "the operator's log says why",
                            )
                            ownership.failClaim(refusal)
                            return ServiceStartOutcome.Refused(refusal)
                        }
                        val record = ServiceStartRecord(
                            digest = digest,
                            runId = launched.runId,
                            correlationId = launched.correlationId,
                            ownerId = launched.ownerId,
                            startedAtMs = launched.startedAtMs,
                        )
                        // The run is now the one a client may ask to cancel, and
                        // this is the only moment the service learns the id it has
                        // to answer that ask with: the receipt carries the id the
                        // CHILD minted.
                        try {
                            supervision.launched(supervised, launched.runId)
                            ownership.completeClaim(record)
                            preparation.acceptedOf(record, configuration, delivered, prepared.paths.stashNames, prepared.binding.toolProvider)
                        } catch (failure: Exception) {
                            // The child HAS launched: an exception here is not a
                            // launch that never happened, and answering as if it
                            // were would leave a run nobody told the client about.
                            // The run is stopped through the port, exactly as the
                            // refusals above stop theirs, the claim is failed with
                            // the first cause, and the refusal says the launch
                            // could not be recorded.
                            job.cancel()
                            val refusal = ServiceRefusal.RunStartRefused(
                                "the-launch-could-not-be-recorded",
                                failure.message ?: "the run was launched but its start could not be recorded",
                            )
                            ownership.failClaim(refusal)
                            return ServiceStartOutcome.Refused(refusal)
                        }
                    }
                }
            }

            LaunchWatcher.Wait.Finished -> {
                val refusal = ServiceRefusal.RunStartRefused(
                    "the-child-died",
                    "the run ended before it owned itself; the operator's log says why",
                )
                ownership.failClaim(refusal)
                ServiceStartOutcome.Refused(refusal)
            }

            LaunchWatcher.Wait.TimedOut -> {
                // The child is stopped through the PORT, which kills the tree
                // it can see: a run that nobody is waiting for any more must
                // not keep a slot of the budget for ever.
                job.cancel()
                val refusal = ServiceRefusal.RunStartRefused(
                    "no-ownership-in-time",
                    "the run did not own itself in time; the operator's log says why",
                )
                ownership.failClaim(refusal)
                ServiceStartOutcome.Refused(refusal)
            }
        }
    }


    /**
     * The thread that waits for the child and keeps the service's own facts
     * true while the run is alive.
     *
     * The child's failure is the RUN's failure and not the service's: the
     * service keeps serving, and the run's own facts say what happened to
     * it. What the thread does NOT do is swallow the run's end: when the
     * child is over, the run is no longer one this service may end, and the
     * slot the budget gave to it goes back.
     *
     * The order inside the `finally` is the contract, because the two facts
     * are read by different hands: the budget answers "may the service start
     * another run?", and the index answers "is there a child to end?". A
     * budget that said "no run in flight" while the index still held the
     * child would let a second run start while the first one is still in the
     * index, and a cancellation arriving in that window would find a child
     * that is already dead.
     *
     * The broker of the run goes FIRST: a token that outlives the child opens
     * nothing, and a broker that cannot be closed must not keep the slot.
     */
    private fun superviseChild(
        job: Job,
        watcher: LaunchWatcher,
        supervision: Supervision,
        taskRequest: TaskExecutionRequest,
        training: Path?,
        ownership: LaunchOwnership,
    ) {
        var end: SupervisedRunEnd? = null
        try {
            val result = runBlocking(job) { port.execute(taskRequest, watcher) }
            end = endOf(result)
        } catch (_: CancellationException) {
            // The child was stopped from the outside: the job that watches it
            // was cancelled. The run's own terminal is written by whoever
            // asked for the stop, and NOT here.
            end = SupervisedRunEnd.Cancelled
        } catch (failure: Exception) {
            // The child's failure is the RUN's failure and not the service's.
            // The CAUSE travels with it: a run that closed without saying what
            // failed is a run whose reader has nowhere to look. The failure
            // that comes out of here is the one the port raised —a child whose
            // pipes broke, a control directory that was swept from under it—
            // and its own words are what name the resource that gave way.
            end = SupervisedRunEnd.Failed(causeOf(failure))
        } finally {
            // Every step is guarded on its own, so a failure in one cannot
            // skip the facts behind it: the cause of the end is already
            // settled in `end`, and the steps below are the facts the rest
            // of the service reads. Their ORDER is the contract above.
            //
            // The archive the child was writing is published BEFORE anything
            // else, because the child is already gone: the JVM wrote the
            // archive when it exited, and the file it wrote is whole.
            runCleanup("publish-archive") { publishArchive(training) }
            ownership.closeLeaseOnce()
            runCleanup("close-run") { closeRunWithoutTerminal(supervision, end) }
            runCleanup("supervision-over") { supervision.over(supervised) }
            runCleanup("remove-job") { liveJobs.remove(job) }
            runCleanup("remove-thread") { liveThreads.remove(Thread.currentThread()) }
            // The slot the budget gave to this run is given back through the
            // ownership, here and nowhere else once the child owns the
            // launch: one run, one slot, one decrement. A counter that is
            // incremented twice and decremented once is a budget that leaks,
            // and a budget that leaks refuses every run after the fourth.
            ownership.releaseSlotOnce()
            runCleanup("signal-finished") { watcher.signalFinished() }
            // The last fact of this child: if the supervisor is closing
            // and nothing accepted is left —no thread in the set any more,
            // this one included— the drain is told from here, after every
            // write this child owed is already settled above.
            fireOnDrainedIfDrained()
        }
    }

    /**
     * Runs one step of the child's closing. A failure of the step is told
     * as a cleanup diagnosis for [operation], and nothing more.
     *
     * The step's own failure is not the run's failure —the end already
     * carries what failed in the child— and letting it escape would skip
     * every fact behind it in the closing order. What the step guards is
     * the ORDER, not the step: each helper keeps its own silence where it
     * already had one. The failure is recorded with the KIND of failure
     * and never with its message: the message may name a resource, a
     * credential or the content of a process, and none of that belongs in
     * the diagnosis. The diagnosis says that this step failed while
     * closing; the cause of the run's end stays where it was settled.
     */
    private fun runCleanup(operation: String, step: () -> Unit) {
        try {
            step()
        } catch (failure: Exception) {
            recordCleanupFailure(CleanupFailure(operation, failure.javaClass.simpleName))
            // The facts behind this one still have to be settled.
        }
    }

    /**
     * What failed, in the words of the failure itself.
     *
     * The KIND first, because it is the fact that does not depend on the
     * message being there: a failure with no message still says what kind of
     * failure it was. The message follows, when it says anything: it is the
     * part that names the resource —"error=0, Cannot allocate memory"— and
     * that is the part the reader of the run cannot do without.
     */
    private fun causeOf(failure: Exception): String {
        val kind = failure.javaClass.simpleName
        val message = failure.message?.trim().orEmpty()
        return if (message.isBlank()) kind else "$kind: $message"
    }

    /**
     * The file the child that TRAINS the shared class archive writes it to,
     * or null when this child does not train it.
     *
     * ## Why the child that compiles is the one that trains
     *
     * Because the archive is a record of the classes a JVM loaded, and the
     * only process that loads the Kotlin compiler is the one that compiles a
     * script. The service never compiles --the child does-- so the archive of
     * a distribution that only ever served runs knows nothing about the
     * compiler, and every child pays more than a second to read those classes
     * from the jar. The first child loads them anyway, and the archive it
     * leaves behind is the one the next children read.
     *
     * ## Why the file is the child's OWN
     *
     * Because the child writes it at its exit, and a reader that finds the
     * archive half written finds a JVM that refuses to start. The child
     * writes to a file of its own and the supervisor renames it over the
     * archive: the rename is atomic, so a reader sees the old archive or the
     * new one, never a file that is being written.
     *
     * ## Why the file is created BEFORE the child starts
     *
     * Because the JVM refuses to start when it cannot write the archive it
     * was told to write. A child that cannot be launched is a run that does
     * not start, and an archive that cannot be written is a slow start.
     */
    private fun trainingArchiveFor(supervisionId: String): Path? {
        val archive = command.sharedArchive ?: return null
        synchronized(archiveLock) {
            // The archive is trained once: a child that arrives when the
            // archive is already trained reads it, and a child that arrives
            // while another one trains it reads it too. The child that trains
            // it is the one that pays for the write, and there is one.
            if (archiveTrained || archiveTraining) return null
            archiveTraining = true
        }
        val target = Path.of(archive)
        val temporary = target.resolveSibling(target.fileName.toString() + "." + supervisionId + ".tmp")
        return try {
            Files.write(temporary, ByteArray(0))
            temporary
        } catch (_: Exception) {
            // The archive cannot be written: this child does not train it, and
            // the next one is free to try again.
            synchronized(archiveLock) { archiveTraining = false }
            null
        }
    }

    /**
     * Publishes the archive the child wrote, when it wrote one.
     *
     * ## Why the rename and not a copy
     *
     * Because a copy is a file that is written while the readers are reading
     * it, and the reader that finds a half written archive finds a JVM that
     * refuses to start. The rename is atomic: the archive is either the one
     * the distribution had or the one the child wrote, and never a file that
     * is in between.
     *
     * ## Why a failure is not the service's failure
     *
     * Because the archive is a cache and the run is not: a run that cannot
     * train the archive still runs, and it starts a second later. The
     * service keeps serving, and the next child may try again.
     */
    private fun publishArchive(temporary: Path?) {
        val file = temporary ?: return
        val archive = command.sharedArchive ?: return
        try {
            // The file has to hold something: the child creates it before it
            // starts, and a child that died before it wrote leaves it EMPTY.
            // An archive with no size is not an archive, and a child that maps
            // one starts a JVM that warns about an archive it cannot read.
            if (!Files.exists(file) || Files.size(file) == 0L) {
                deleteQuietly(file)
                return
            }
            val target = Path.of(archive)
            try {
                Files.move(
                    file,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                // A filesystem that cannot rename atomically still renames: the
                // move without the flag is a rename on the same filesystem.
                Files.move(file, target, StandardCopyOption.REPLACE_EXISTING)
            }
            synchronized(archiveLock) { archiveTrained = true }
        } catch (failure: Exception) {
            deleteQuietly(file)
            // The failure travels to the closing step that called this one,
            // which tells it as a cleanup diagnosis: publishing was
            // attempted, and it did not land.
            throw failure
        } finally {
            synchronized(archiveLock) { archiveTraining = false }
        }
    }

    /**
     * Deletes [file] and says nothing about it.
     *
     * A leftover temporary file is not a fact the service has to keep, and a
     * file that cannot be deleted is not a reason to stop serving.
     */
    private fun deleteQuietly(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (_: Exception) {
            // Nothing to do.
        }
    }

    /**
     * How the child ended, as the port says it.
     *
     * The port answers with a result and not with an exception when the child
     * ended on its own, and the result says WHICH of the three it was: the
     * watchdog killed it, somebody cancelled it, or it exited.
     */
    private fun endOf(result: TaskExecutionResult): SupervisedRunEnd = when {
        result.timedOut -> SupervisedRunEnd.TimedOut
        result.cancelled -> SupervisedRunEnd.Cancelled
        else -> SupervisedRunEnd.Ended(result.exitCode)
    }

    /**
     * Closes the run whose child ended WITHOUT a terminal.
     *
     * ## Why the run is closed HERE and not by the child
     *
     * Because the child that could not write its terminal is DEAD: the
     * watchdog kills it with a signal that gives the JVM no chance to write
     * anything, and a run whose writer is gone can never write its own
     * bookend. Such a run stays open for ever, and a client that waits for
     * its terminal waits for ever.
     *
     * ## Why the run that somebody asked to close is NOT closed here
     *
     * Because the cancel lane writes the terminal of the run it cancels,
     * through the control port and under the lease of the run. A supervisor
     * that wrote a second terminal for the same run would give the run two
     * truths about its own end, and the reader would take the last one it
     * sees. The flag is raised BEFORE the child is stopped, so the thread
     * that watches the child always sees it before it can close the run.
     *
     * ## Why a failure to close is not the service's failure
     *
     * Because the run is the one that is broken, not the service: a store
     * that refuses the write leaves the run open, and the operator sees that
     * in the store itself. The service keeps serving the other runs. The
     * failure is not swallowed HERE: it travels to the closing step that
     * called this one, which tells it as a cleanup diagnosis for this run
     * and goes on with the steps behind it.
     */
    private fun closeRunWithoutTerminal(supervision: Supervision, end: SupervisedRunEnd?) {
        val runId = supervision.runId() ?: return
        if (end == null || supervision.isClosedByRequest()) return
        closer.closeWithoutTerminal(runId, end)
    }

    /**
     * Takes a slot of the budget, or says there is none.
     *
     * The increment is atomic and the refusal undoes it, so two workers
     * racing for the last slot cannot both take it.
     */
    private fun takeSlot(): Boolean {
        val live = liveRuns.incrementAndGet()
        if (live <= limits.maxSupervisedRuns) return true
        liveRuns.decrementAndGet()
        return false
    }

    /**
     * Ends the child that runs [runId], and says whether there was one.
     *
     * ## Why the wait is here
     *
     * Because the durable terminal is written AFTER the child is gone, and
     * the port writes it only when the run's lease is free: the lease is
     * held by the child while the child lives, so a cancellation that did
     * not wait would be refused with "the lease is held by another" —the
     * truth, and a truth that would make the cancellation useless.
     *
     * The wait is BOUNDED: a child that does not die in time does not hold
     * the caller for ever, and the port says what it finds.
     *
     * ## Why the answer is a boolean and not a refusal
     *
     * Because there is nothing to refuse: a run this service does not
     * supervise has no child here, and the closing of such a run is the
     * port's business alone. The two halves of a cancellation are separate
     * facts, and this half says whether there was anything to end.
     */
    override fun end(runId: String): Boolean {
        val supervision = supervised[runId] ?: return false
        // The run is being closed by the caller of this door, and that caller
        // writes the terminal of the run: the flag is raised BEFORE the child
        // is stopped, so the thread that watches the child does not write a
        // second terminal for a run that is being closed elsewhere.
        supervision.markClosedByRequest()
        // The child is ended through the PORT, which kills the tree it can
        // see: a run nobody waits for any more must not keep running.
        supervision.job.cancel()
        val thread = supervision.thread
        if (thread != null) {
            try {
                thread.join(CANCEL_WAIT_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    /**
     * Ends the runs this service supervises.
     *
     * A supervisor that leaves children behind when it stops is not a
     * supervisor: the cancellation goes through the port, which kills the
     * tree it can see, and the wait gives that kill the time it needs
     * before the process ends.
     *
     * ## The budget is ONE for every child
     *
     * The deadline is computed once, before the first child is joined, and
     * each join only gets what is left of it: a stop with four children
     * waits [SHUTDOWN_WAIT_MILLIS] in total, not four times that long. The
     * budget a child spends waiting is spent for the children behind it.
     *
     * ## What happens to a child that outlives the budget
     *
     * The child is INTERRUPTED, and told as a cleanup diagnosis, and it
     * STAYS in the index: its job, its thread and its supervision are not
     * dropped, because the child has not ended and dropping the record of
     * it would classify a live child as closed with no evidence. A stop
     * asked again later joins what is left with a fresh budget, so the
     * closing of such a child is retried and never pronounced done early.
     *
     * ## What an interruption of the stop itself means
     *
     * The join that was interrupted stops joining the children behind it,
     * the survivors get the same treatment as any other child that
     * outlived the budget, and the interrupt status of the caller is
     * restored before returning: the caller was interrupted, and that
     * fact is the caller's to read, not this stop's to swallow.
     *
     * ## Why two stops at once are serialized
     *
     * The shutdown hook and the end of the verb can both ask for the stop
     * in the same moment. The second waits for the first to finish and
     * then reads the state it left: one budget, computed once, and one
     * treatment of the children that outlived it.
     *
     * ## The admission stops before the joins
     *
     * The first step moves the supervisor from open to closing, before any
     * job is cancelled. A start asked afterwards is refused at the door;
     * a start already in flight keeps its reservation until the launch
     * gate, where the closing revokes it instead of letting it register a
     * thread behind this stop. The reservations still in flight share
     * this same budget: the stop waits for them in one wait, and whoever
     * is left when it runs out is told and kept counted —never dropped,
     * because a dropped reservation would launch unseen.
     *
     * ## An interruption is told apart from the deadline
     *
     * A survivor of a budget that ran out is told as
     * `ShutdownDeadlineExceeded`; a survivor of a stop that was itself
     * interrupted is told as `InterruptedException`. The two facts are
     * different —one is the children's, the other is the caller's— and
     * the diagnosis keeps them apart so a reader does not repay a machine
     * for an interruption or an interruption for a machine.
     *
     * ## The last ending tells the drain
     *
     * When the stop finds nothing left, the drain is told at once; when
     * children or reservations outlive it, the drain is told by whichever
     * of them ends last, with no further stop asked. The telling is once:
     * only the thread that moves the supervisor to closed tells it.
     */
    override fun close() {
        synchronized(closeLock) {
            // The admission stops BEFORE anything is joined: from here a
            // start still in flight revokes its reservation at the launch
            // gate instead of registering a thread behind this closing.
            synchronized(lifecycleLock) {
                if (lifecycle == Lifecycle.Open) lifecycle = Lifecycle.Closing
            }
            val deadline = monotonicMillis() + shutdownWaitMillis
            liveJobs.toList().forEach { it.cancel() }
            var interrupted = false
            for (thread in liveThreads.toList()) {
                val remaining = shutdownRemainingMillis(deadline, monotonicMillis())
                if (remaining <= 0L) break
                try {
                    thread.join(remaining)
                } catch (_: InterruptedException) {
                    interrupted = true
                    break
                }
            }
            val survivorKind = if (interrupted) "InterruptedException" else "ShutdownDeadlineExceeded"
            liveThreads.toList().filter { it.isAlive }.forEach { survivor ->
                survivor.interrupt()
                recordCleanupFailure(CleanupFailure("shutdown-wait", survivorKind))
            }
            if (!interrupted && synchronized(lifecycleLock) { startupReservations > 0 }) {
                if (awaitStartupReservationsDrained(deadline) == ReservationDrain.Interrupted) {
                    interrupted = true
                }
            }
            val pendingKind = if (interrupted) "InterruptedException" else "ShutdownDeadlineExceeded"
            val stillPending = synchronized(lifecycleLock) { startupReservations }
            repeat(stillPending) {
                recordCleanupFailure(CleanupFailure("shutdown-wait", pendingKind))
            }
            if (interrupted) Thread.currentThread().interrupt()
            fireOnDrainedIfDrained()
        }
    }

    /** How a wait for the startup reservations to drain came to its end. */
    private enum class ReservationDrain {
        /** Every reservation ended: launched or revoked. */
        Drained,

        /** The shared budget ran out with reservations still in flight. */
        DeadlineExceeded,

        /** The thread that waited was interrupted. */
        Interrupted,
    }

    /**
     * Waits until no startup reservation is in flight, until [deadlineMillis]
     * in the monotonic scale, or until this thread is interrupted.
     *
     * One wait for every reservation: giving one back notifies, and the
     * count is judged again under [lifecycleLock]. A reservation that is
     * still counted when the budget runs out is not dropped —it revokes
     * itself at the launch gate when its preparation resumes— it is only
     * told, by the caller, as the wait that could not drain it.
     */
    private fun awaitStartupReservationsDrained(deadlineMillis: Long): ReservationDrain {
        synchronized(lifecycleLock) {
            while (startupReservations > 0) {
                val remaining = shutdownRemainingMillis(deadlineMillis, monotonicMillis())
                if (remaining <= 0L) return ReservationDrain.DeadlineExceeded
                try {
                    (lifecycleLock as Object).wait(remaining)
                } catch (_: InterruptedException) {
                    return ReservationDrain.Interrupted
                }
            }
            return ReservationDrain.Drained
        }
    }

    /**
     * The derivations the supervisor owns.
     *
     * They are visible to the module because a test has to be able to
     * reproduce the record of the starts that a service that DIED leaves
     * behind: the key a client chose, derived the way the service derives
     * it, and the fingerprint of the request it made.
     */
    internal companion object {
        /**
         * How long a stop waits, in total, for every child to be ended.
         *
         * One budget for all the children together: the wait for the
         * first child spends the time the others have left.
         */
        const val SHUTDOWN_WAIT_MILLIS: Long = 2_000L

        /**
         * The time left of a shutdown budget that ends at [deadlineMillis].
         *
         * Zero when the budget is spent or overspent: a join is never
         * handed a negative time, and a budget already spent joins nobody.
         *
         * @param deadlineMillis when the shared budget ends, in the same
         *   monotonic scale as [nowMillis].
         * @param nowMillis the current monotonic reading.
         */
        internal fun shutdownRemainingMillis(deadlineMillis: Long, nowMillis: Long): Long =
            (deadlineMillis - nowMillis).coerceAtLeast(0L)

        /**
         * How long a cancellation waits for the child to be gone.
         *
         * The terminal durable is written after the child dies, and the port
         * writes it only when the lease is free. Ten seconds is long enough
         * for a process that is being destroyed for it to die, and short
         * enough that a caller is not left waiting for a child that does not
         * want to die.
         */
        const val CANCEL_WAIT_MILLIS: Long = 10_000L

        /** The name of the file the child's error output goes to. */
        const val CHILD_LOG_NAME: String = "child.err.log"

        /**
         * The name of the snapshot of the configuration, inside the
         * supervision's own directory.
         *
         * It is a NAME and not a path, and the directory is the service's
         * own: the client never names a file, it names a script and a
         * workspace by their names inside the directories the operator
         * admitted, and the configuration does not open a third door.
         */
        const val RUN_CONFIG_NAME: String = "run-config.json"

        /**
         * The name of the snapshot of the parameters.
         *
         * It is a name of its own and not a second field of the configuration's snapshot: the
         * configuration is the environment of the steps and the parameters are the inputs the
         * pipeline declares, and two documents that carry one thing each are two documents
         * that can be read apart.
         */
        const val RUN_INPUTS_NAME: String = "run-inputs.json"

        /**
         * The fingerprint of the request that is made.
         *
         * The two names the client controls and the configuration it
         * delivered, and nothing else: the policy, the deadline and the
         * argv are the service's, and a request that repeats with the same
         * names AND the same configuration IS the same request.
         *
         * The length of EACH name travels WITH it, because two different
         * pairs of names can produce the same text when they are simply
         * stuck together: `ab` with `c` is not `a` with `bc`. A name that
         * is absent is not the same as a name that is empty, and the
         * fingerprint says so with a length of `-1` for the absent one.
         *
         * The configuration travels in its CANONICAL form, which is
         * length-prefixed as well: a plain join would make
         * `{"A":"1","B":"2"}` and `{"A":"1\nB=2"}` the same request, and
         * the second request would then be answered with the run of the
         * first, running with the first's configuration.
         *
         * A request WITHOUT a configuration keeps the fingerprint it had
         * before the configuration existed: the suffix is only appended
         * when there is something to append, so the records of the starts
         * that were written before are still comparable with the ones that
         * are written now.
         */
        fun digestOf(
            script: String,
            workspace: String?,
            configuration: RunConfiguration = RunConfiguration.EMPTY,
            parameterContract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec> = emptyList(),
            parameters: Map<String, String> = emptyMap(),
            providers: ProviderBindings = ProviderBindings(),
            sensitiveParameters: List<String> = emptyList(),
        ): String {
            val base = workspace?.let { workspaceText ->
                script.length.toString() + ":" + script + "|" +
                    workspaceText.length.toString() + ":" + workspaceText
            } ?: (script.length.toString() + ":" + script + "|-1:")
            val canonical = RunConfiguration.canonicalText(configuration.values)
            val withConfiguration = if (canonical.isEmpty()) {
                base
            } else {
                base + "#" + canonical.length.toString() + ":" + canonical
            }
            // The parameters travel in a carrier of their OWN, and the marker is
            // one the configuration's canonical text can never begin with: a
            // request that carries a configuration and a request that carries
            // parameters with the same texts are DIFFERENT requests, and a
            // fingerprint that could not tell them apart would answer the
            // second one with the run of the first.
            val parametersText = RunInputs.canonicalText(parameterContract, parameters)
            val withParameters = if (parametersText.isEmpty()) {
                withConfiguration
            } else {
                withConfiguration + "@p:" + parametersText.length.toString() + ":" + parametersText
            }
            // The provider reference travels in a carrier of ITS OWN, appended only when the
            // request names one, so that the fingerprint of every request that names none is
            // the fingerprint it had. The keys are sorted and distinct: the order a request
            // lists them in does not make it another request.
            val providerText = providers.configurationProvider?.let(::providerCanonicalText).orEmpty()
            val withProvider = if (providerText.isEmpty()) {
                withParameters
            } else {
                withParameters + "@c:" + providerText.length.toString() + ":" + providerText
            }
            // The credential provider travels in a carrier of its own as well, appended only when
            // the request names one: a start that asks the same run with another controller is
            // another request, and the fingerprint of every start that names none is unchanged.
            val withCredentials = providers.credentialProvider?.let {
                withProvider + "@k:" + it.length.toString() + ":" + it
            } ?: withProvider
            // The stash imports travel in a carrier of their own, in ORDER, appended only when
            // the request carries some: the same run with other stashes is another request, and
            // the fingerprint of every start that carries none is unchanged.
            val withStashes = if (providers.stashes.isEmpty()) {
                withCredentials
            } else {
                withCredentials + "@s:" + providers.stashes.joinToString("|") { it.length.toString() + ":" + it }
            }
            // The tool provider travels in a carrier of its own, appended only when the request
            // names one: a start that asks the same run with another controller is another
            // request, and the fingerprint of every start that names none is unchanged.
            val withTools = providers.toolProvider?.let {
                withStashes + "@t:" + it.length.toString() + ":" + it
            } ?: withStashes
            // The sensitive names travel in a carrier of their own, appended only when the
            // request declares some: the same values persisted under different names are
            // snapshots of different content, so they are different requests — and the
            // fingerprint of every start that declares none is unchanged. The names are
            // sorted and distinct: the order a request lists them in does not make it
            // another request. Only NAMES enter the fingerprint; the values they protect
            // are already covered by the parameters' own carrier above.
            val sensitiveText = sensitiveParameters.distinct().sorted()
                .joinToString("|") { it.length.toString() + ":" + it }
            val withSensitive = if (sensitiveText.isEmpty()) {
                withTools
            } else {
                withTools + "@x:" + sensitiveText.length.toString() + ":" + sensitiveText
            }
            return ServiceAuthorizations.digestOf(withSensitive)
        }

        /** The canonical text of [provider]: the name and the keys, length-prefixed. */
        private fun providerCanonicalText(provider: ServiceProviderReference): String =
            (listOf(provider.provider) + provider.keys.distinct().sorted())
                .joinToString("|") { it.length.toString() + ":" + it }

        /**
         * The key a client stores its starts under.
         *
         * The credential's digest and the client's own key, joined. The
         * join is the one that makes the key a key OF A CLIENT: two
         * clients that choose the same word are two different requests,
         * and a client that could read the run of another client would be
         * a hole in the boundary the credential draws.
         */
        fun registryKeyOf(credentialDigest: String, key: String): String =
            credentialDigest + ":" + key
    }
}

/**
 * One child the service watches.
 *
 * ## What it holds
 *
 * The [job] that ends the child —through the port, which kills the tree it
 * can see— and the [thread] that waits for it, so that a cancellation can
 * WAIT for the child to be really gone.
 *
 * ## Why the run id is filled LATE
 *
 * Because the id a client names is the one the CHILD minted, and the child
 * mints it when it takes its lease: before the receipt arrives there is no
 * id to index by. The [launched] call is the moment the service learns it.
 *
 * ## Why the ending is a FLAG and not only a removal
 *
 * Because the two events race: a child can die before its receipt is read,
 * and a receipt that arrives after the child died would put a dead child
 * back into the index. The flag makes the removal and the registration
 * agree, whichever comes first.
 */
/**
 * One closing step that failed while a run was being closed, and was
 * absorbed so the closing could go on.
 *
 * [operation] names the step that was attempted —closing the broker,
 * giving the slot back, releasing the claim, publishing the archive,
 * closing the run, and so on— and [kind] is the simple name of the class
 * of the failure. The failure's MESSAGE is deliberately not carried: a
 * message may name a path, a credential or the content of a process, and
 * none of that belongs in a diagnosis. What the reader needs is that the
 * step was attempted and did not land, and of what kind it failed.
 *
 * A cleanup failure is not an operational one, and the two stay apart: an
 * operational failure —the claim that could not be completed, the child
 * that failed— travels to the caller that owns it and is never told here.
 * This type is only for the failures the closing absorbed on purpose, so
 * that absorbing them does not also erase them.
 *
 * @property operation the closing step that failed, by its fixed name.
 * @property kind the simple name of the failure's class.
 */
internal data class CleanupFailure(
    val operation: String,
    val kind: String,
)

/**
 * The bounded retention of the cleanup diagnoses of one service, and the
 * telling of each one to a sink.
 *
 * ## A ring, not a growing list
 *
 * A service that runs for months absorbs a failure now and then while a
 * broken step fails every time. A list that kept them all would grow
 * without bound for the life of the process, which is exactly the life a
 * service has. So the retention holds at most [capacity] diagnoses, the
 * newest ones: a diagnosis recorded at a full log displaces the oldest
 * retained one, and the displacement is counted in
 * [CleanupDiagnosis.discarded] rather than forgotten silently, so the
 * retained diagnoses plus the count are every diagnosis ever recorded.
 *
 * ## Keeping and telling are two steps, in that order
 *
 * [record] retains first and tells afterwards, outside the lock that
 * guards the retention: the diagnosis survives a sink that cannot take
 * it, and a slow or failing sink holds neither the writers behind it nor
 * the readers asking after the retention. A sink failure is absorbed
 * here for the same reason the reported failure was absorbed by the
 * closing: neither may skip the steps behind this one.
 *
 * ## Readers ask for a snapshot, never for the retention itself
 *
 * [snapshot] copies the retained diagnoses and reads the discard count
 * under the same lock, so the two halves a reader sees together were
 * true together: nothing recorded is in neither half, and nothing is in
 * both. The copy is at most [capacity] entries, so asking is bounded
 * work however long the service has been running.
 *
 * @property capacity how many diagnoses are retained at most; must be positive.
 * @property sink where each recorded diagnosis is also told, after it is retained.
 */
internal class CleanupFailureLog(
    private val capacity: Int,
    private val sink: (CleanupFailure) -> Unit,
) {

    init {
        require(capacity > 0) { "the retention capacity must be positive" }
    }

    /** The lock that guards the retention together with its discard count. */
    private val lock = Any()

    /** The diagnoses retained, oldest first. Guarded by [lock]. */
    private val retained = ArrayDeque<CleanupFailure>()

    /** How many recordings displaced an older diagnosis. Guarded by [lock]. */
    private var discarded: Long = 0L

    /**
     * Retains [failure] —displacing the oldest retained diagnosis, and
     * counting the displacement, when the retention is full— and then
     * tells it to the sink.
     *
     * The telling happens outside [lock] and its failure is absorbed: a
     * reader is never waited on by a sink, and a sink that cannot take a
     * diagnosis never takes the closing steps behind this one with it.
     */
    fun record(failure: CleanupFailure) {
        synchronized(lock) {
            if (retained.size == capacity) {
                retained.removeFirst()
                discarded += 1L
            }
            retained.addLast(failure)
        }
        try {
            sink(failure)
        } catch (_: Exception) {
            // The diagnosis is already retained; the closing goes on.
        }
    }

    /** One consistent reading of the retention and its discard count. */
    fun snapshot(): CleanupDiagnosis = synchronized(lock) {
        CleanupDiagnosis(retained = retained.toList(), discarded = discarded)
    }
}

/**
 * What a reader can ask after about the closings this service absorbed.
 *
 * [retained] holds the newest diagnoses, in the order they were absorbed,
 * and never more than the retention that holds them. [discarded] counts
 * how many recorded diagnoses are no longer retained because a newer one
 * took their place: retained and discarded together are every diagnosis
 * ever recorded, so a reader can tell a quiet service from a service whose
 * closings keep failing into a full log — the second says so in its count
 * even though the early failures themselves are gone.
 *
 * @property retained the diagnoses still held, in the order they were absorbed.
 * @property discarded how many recorded diagnoses were displaced by newer ones.
 */
internal data class CleanupDiagnosis(
    val retained: List<CleanupFailure>,
    val discarded: Long,
)


/**
 * The ownership of ONE start: the slot it took, the broker it opened and the
 * claim it made, from the moment the slot is taken until the child is over.
 *
 * ## The states, and who may move between them
 *
 * A launch is PREPARED while the caller still owns it: preparation may fail,
 * and [failBeforeTransfer] gives everything back. Once the child thread is
 * started the launch is OWNED BY THE CHILD, and only the thread that watches
 * the child gives the slot and the broker back, when the child is over. A
 * launch that is already closed answers every later transition with false:
 * the second caller is not a second release, it is a no-op that says so.
 *
 * ## Exactly once, and the first cause preserved
 *
 * The slot, the broker and the claim are settled through compare-and-set
 * guards, so racing callers —preparation failing while the child thread
 * ends, a refusal recorded while the timeout fires— settle each of them one
 * time and one time only. A cleanup step that itself fails does not replace
 * the refusal the caller already holds, and does not skip the steps behind
 * it: the first cause is the one in the refusal, and the rest of the cleanup
 * still runs. The failure is told, once, to the diagnosis the ownership was
 * given: the step that failed and the kind of failure, never its message.
 * A cleanup failure is not the refusal the caller holds, and the two must
 * stay distinguishable for whoever reads the diagnosis.
 *
 * ## The claim is settled apart from the slot and the broker
 *
 * A run that was launched and then refused, or that did not own itself in
 * time, fails its claim while its slot and its broker still belong to the
 * child thread: the child is stopped through the port, and the thread that
 * watches it is the one that gives the slot and the broker back. Failing the
 * claim here must not give them back early, and giving them back at the end
 * must not fail a claim that was already completed.
 *
 * The ownership itself knows only the key of the claim (null when the
 * client chose none) and the four settlements it performs through the
 * functions it was given: releasing the claim with its refusal, completing
 * it with the record of the start, giving the slot of the budget back, and
 * closing the broker of the run when it had one.
 */
internal class LaunchOwnership(
    private val key: String?,
    private val failClaimOf: (String, ServiceRefusal) -> Unit,
    private val completeClaimOf: (String, ServiceStartRecord) -> Unit,
    private val releaseSlotOf: () -> Unit,
    private val closeLeaseOf: (RunBrokerLease?) -> Unit,
    private val onCleanupFailure: (CleanupFailure) -> Unit = {},
) {

    /** Where the launch stands between prepared, owned by the child and closed. */
    private enum class Stage {
        Prepared,
        OwnedByChild,
        Closed,
    }

    /** The stage of the launch, moved only by compare-and-set. */
    private val stage = AtomicReference(Stage.Prepared)

    /** Whether the claim was already failed or completed. */
    private val claimSettled = AtomicBoolean(false)

    /** Whether the slot was already given back. */
    private val slotReleased = AtomicBoolean(false)

    /** Whether the broker was already closed. */
    private val leaseClosed = AtomicBoolean(false)

    /** The broker of the run, attached when it is opened and before anything may close it. */
    @Volatile
    private var lease: RunBrokerLease? = null

    /**
     * Takes the broker [opened] into this ownership.
     *
     * Attachment happens in the launch order —after the broker opened and
     * before the argv that names it—, so a closing that follows always finds
     * the lease. One that somehow arrives first is answered here: a broker
     * attached to an ownership that is already closed is closed at once,
     * never kept by a launch that is over.
     */
    fun attachLease(opened: RunBrokerLease?) {
        lease = opened
        if (opened != null && leaseClosed.get()) closeQuietly(opened)
    }

    /**
     * Says the child thread owns the launch from now on.
     *
     * True when this call made the move; false when the launch was already
     * closed, which means the child ended before the move was recorded and
     * its own thread has already given the slot and the broker back.
     */
    fun transferToChild(): Boolean = stage.compareAndSet(Stage.Prepared, Stage.OwnedByChild)

    /**
     * Gives back everything a launch that never transferred still holds.
     *
     * The broker is closed first, then the slot is given back, then the
     * claim is released with [refusal]: the same order the separate paths
     * took before this ownership existed. Only the caller that moves the
     * launch to closed does any of it, and only when the child never took
     * it: after the transfer this is a no-op, because the child thread is
     * the one that gives the slot and the broker back.
     */
    fun failBeforeTransfer(refusal: ServiceRefusal): Boolean {
        if (!stage.compareAndSet(Stage.Prepared, Stage.Closed)) return false
        closeLeaseOnce()
        releaseSlotOnce()
        failClaim(refusal)
        return true
    }

    /**
     * Releases the claim with [refusal], exactly once.
     *
     * False when the claim was already settled —completed by a receipt that
     * proved the run owns itself, or failed by an earlier refusal—: a claim
     * settled twice would tell a waiting caller one fact and then another.
     */
    fun failClaim(refusal: ServiceRefusal): Boolean {
        if (!claimSettled.compareAndSet(false, true)) return false
        val claimKey = key ?: return true
        try {
            failClaimOf(claimKey, refusal)
        } catch (failure: Exception) {
            reportCleanupFailure("fail-claim", failure)
            // The refusal is already the caller's answer; a registry that
            // cannot record it must not replace it with an exception, nor
            // unsettle a claim the caller has already been told about.
        }
        return true
    }

    /**
     * Completes the claim with [record], exactly once.
     *
     * A completion that itself fails is NOT settled: the launch is already
     * out —the child launched— so the caller answers for that failure, and
     * failing the claim afterwards has to stay possible. The failure is
     * thrown back to the caller that owns the recording, never swallowed.
     */
    fun completeClaim(record: ServiceStartRecord): Boolean {
        if (!claimSettled.compareAndSet(false, true)) return false
        val claimKey = key ?: return true
        try {
            completeClaimOf(claimKey, record)
        } catch (failure: Exception) {
            claimSettled.set(false)
            throw failure
        }
        return true
    }

    /** Closes the broker of the run, exactly once and in whichever state the launch stands. */
    fun closeLeaseOnce() {
        if (!leaseClosed.compareAndSet(false, true)) return
        closeQuietly(lease)
    }

    /**
     * Gives the slot of the budget back, exactly once.
     *
     * Giving it back also closes the launch: a slot returned by the thread
     * that watches the child is the last fact of the launch, and a caller
     * that arrives afterwards with a failure before transfer finds the
     * launch closed and the slot already back.
     */
    fun releaseSlotOnce() {
        if (!slotReleased.compareAndSet(false, true)) return
        try {
            releaseSlotOf()
        } catch (failure: Exception) {
            reportCleanupFailure("release-slot", failure)
            // A budget that cannot count back must not skip the facts that
            // follow it in the caller, and must not be counted twice either.
        }
        markClosed()
    }

    /**
     * Closes a broker without letting its failure replace the fact being settled.
     *
     * The failure is told as a cleanup diagnosis for closing the broker:
     * what a broker that cannot be closed leaves is swept at the next
     * start, and failing here would skip the facts behind it — but
     * absorbing the failure must not erase that it happened.
     */
    private fun closeQuietly(opened: RunBrokerLease?) {
        try {
            closeLeaseOf(opened)
        } catch (failure: RunBrokerCloseException) {
            // Each step the closing attempted is told apart: a broker that would not stop,
            // a directory left for the next sweep and a provider that would not close are
            // three diagnoses, not one that names none of them.
            failure.failures.forEach { step ->
                reportCleanupFailure("close-lease:${step.step}", step.kind)
            }
        } catch (failure: Exception) {
            reportCleanupFailure("close-lease", failure)
        }
    }

    /**
     * Tells one absorbed cleanup failure to the diagnosis sink.
     *
     * Only the step and the KIND of the failure travel: the message is
     * left behind on purpose, because it may carry what no diagnosis
     * should repeat. A sink that itself fails is absorbed here — the
     * settlement that absorbed [failure] still has to be completed by
     * its caller, and a broken diagnosis must not skip the facts behind
     * this settlement either.
     */
    private fun reportCleanupFailure(operation: String, failure: Exception) {
        reportCleanupFailure(operation, failure.javaClass.simpleName)
    }

    private fun reportCleanupFailure(operation: String, kind: String) {
        try {
            onCleanupFailure(CleanupFailure(operation, kind))
        } catch (_: Exception) {
            // The closing that absorbed the failure goes on without it.
        }
    }

    /** Moves the launch to closed from whichever stage it still stands in. */
    private fun markClosed() {
        while (true) {
            val current = stage.get()
            if (current == Stage.Closed || stage.compareAndSet(current, Stage.Closed)) return
        }
    }
}

private class Supervision(
    /** The job that ends the child. */
    val job: Job,
) {

    /** The thread that waits for the child. */
    @Volatile
    var thread: Thread? = null

    /** The lock that guards [ended] and [runId]. */
    private val lock = Any()

    /** Whether the child is already over. */
    private var ended = false

    /** The id the child minted, when it has minted one. */
    private var runId: String? = null

    /** Whether somebody asked for this run to be closed. */
    private var closedByRequest = false

    /**
     * Records the id the child minted, and indexes the supervision by it.
     *
     * A child that is already over is NOT indexed: the receipt can arrive
     * after the death of the child, and a dead child in the index would be a
     * run the service would wait for.
     */
    fun launched(index: ConcurrentHashMap<String, Supervision>, childRunId: String) {
        synchronized(lock) {
            if (ended) return
            runId = childRunId
            index[childRunId] = this
        }
    }

    /**
     * Says that the child is over, and takes the supervision out of the index.
     */
    fun over(index: ConcurrentHashMap<String, Supervision>) {
        synchronized(lock) {
            ended = true
            runId?.let { index.remove(it, this) }
        }
    }

    /**
     * The id the child minted, when it has minted one.
     *
     * It is the id the CLIENT knows, and not the id of the supervision: the
     * run's own facts are under the id the child minted.
     */
    fun runId(): String? = synchronized(lock) { runId }

    /** Whether somebody asked for this run to be closed. */
    fun isClosedByRequest(): Boolean = synchronized(lock) { closedByRequest }

    /**
     * Says that somebody asked for this run to be closed.
     *
     * The flag is raised BEFORE the child is stopped, because the thread that
     * watches the child reads it AFTER the child is over: a flag raised
     * afterwards would arrive too late to keep the supervisor from writing a
     * second terminal for a run the cancel lane is closing.
     */
    fun markClosedByRequest() {
        synchronized(lock) { closedByRequest = true }
    }
}

/**
 * What the child's receipt of its own launch said.
 */
internal sealed interface ServiceLaunchReceipt {

    /** The run took its ownership. */
    data class Launched(
        val runId: String,
        val correlationId: String,
        val ownerId: String,
        val startedAtMs: Long,
    ) : ServiceLaunchReceipt

    /** The run refused to start, and this is its reason. */
    data class Refused(val reason: String) : ServiceLaunchReceipt

    /**
     * The line claimed the receipt schema but is not a receipt the producer
     * writes: evidence of nothing, and never a launch.
     */
    data object Invalid : ServiceLaunchReceipt
}

/**
 * The watcher of a child's output.
 *
 * ## What it looks for
 *
 * The receipt of the launch, and nothing else: the child prints it on its
 * standard output, in one line, as soon as it owns itself. The rest of the
 * child's output is the run's own, and the run's facts live in the store.
 *
 * ## Why the lines are assembled, in bytes
 *
 * Because the port delivers the output in CHUNKS, and a line can be split
 * between two of them. A receipt that arrives in halves is a receipt that
 * was never read, and a run that owns itself and is not believed is a run
 * that is refused.
 *
 * The assembly is byte by byte, and decoding waits for a complete line:
 * a chunk boundary may fall inside a multi-byte UTF-8 sequence, and
 * decoding each chunk on its own would corrupt the characters the cut
 * separates. Only a whole line is decoded, once. A line that grows past
 * the limit is dropped whole, together with whatever continues it until
 * its LF: the fragment after an overflow is never read as a line of its
 * own, and the line after that LF is read normally.
 */
internal class LaunchWatcher(
    private val logFile: Path?,
) : ExecutionOutputSink {

    /** What the watcher is waiting for. */
    private val state = AtomicReference<LaunchWatcher.Wait?>(null)

    /** The latch that is released when there is something to say. */
    private val arrived = CountDownLatch(1)

    /** The bytes of the line being assembled. */
    private val buffer = ByteArrayOutputStream()

    /** Whether the line being assembled overflowed and is dropped until its LF. */
    private var discardingOversizedLine = false

    /** The lock that guards the buffer. */
    private val bufferLock = Any()

    override suspend fun append(chunk: OutputChunk) {
        if (chunk.stream == TaskStream.STDERR) {
            writeToLog(chunk.data)
            return
        }
        val lines = synchronized(bufferLock) {
            val found = mutableListOf<String>()
            var offset = 0
            while (offset < chunk.data.size) {
                val newline = indexOfLf(chunk.data, offset)
                if (discardingOversizedLine) {
                    if (newline < 0) {
                        offset = chunk.data.size
                    } else {
                        discardingOversizedLine = false
                        offset = newline + 1
                    }
                    continue
                }
                if (newline < 0) {
                    val segmentSize = chunk.data.size - offset
                    if (buffer.size() + segmentSize > MAX_LINE_BYTES) {
                        buffer.reset()
                        discardingOversizedLine = true
                    } else {
                        buffer.write(chunk.data, offset, segmentSize)
                    }
                    offset = chunk.data.size
                } else {
                    val segmentSize = newline - offset
                    if (buffer.size() + segmentSize > MAX_LINE_BYTES) {
                        buffer.reset()
                    } else {
                        buffer.write(chunk.data, offset, segmentSize)
                        found += String(buffer.toByteArray(), StandardCharsets.UTF_8)
                        buffer.reset()
                    }
                    offset = newline + 1
                }
            }
            found
        }
        for (line in lines) {
            val receipt = parseLaunchReceipt(line) ?: continue
            if (state.compareAndSet(null, LaunchWatcher.Wait.Receipt(receipt))) arrived.countDown()
            return
        }
    }

    /**
     * Writes the child's error output in the operator's log.
     *
     * The log is a convenience and not a guarantee: a log that cannot be
     * written does not stop the run, because the run is not the service's
     * business and the service is not the run's.
     */
    private fun writeToLog(data: ByteArray) {
        val target = logFile ?: return
        try {
            Files.write(
                target,
                data,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            )
        } catch (_: Exception) {
            // Nothing to do: the log is best-effort.
        }
    }

    /**
     * Says that the child is over, when it is over before saying anything.
     */
    fun signalFinished() {
        if (state.compareAndSet(null, LaunchWatcher.Wait.Finished)) arrived.countDown()
    }

    /**
     * Waits for the receipt, for the end of the child, or for the deadline.
     */
    fun await(millis: Long): LaunchWatcher.Wait {
        val got = arrived.await(millis, TimeUnit.MILLISECONDS)
        if (!got) return LaunchWatcher.Wait.TimedOut
        return state.get() ?: LaunchWatcher.Wait.Finished
    }

    /**
     * The four things the watcher can be waiting for.
     */
    sealed interface Wait {
        /** The receipt arrived. */
        data class Receipt(val receipt: ServiceLaunchReceipt) : Wait

        /** The child ended without saying anything. */
        data object Finished : Wait

        /** The deadline went by. */
        data object TimedOut : Wait
    }

    private companion object {

        /** The biggest line the watcher is willing to assemble, in bytes without its LF. */
        const val MAX_LINE_BYTES: Int = 64 * 1024

        /** The offset of the first LF in [data] at or after [from], or -1 when there is none. */
        fun indexOfLf(data: ByteArray, from: Int): Int {
            for (index in from until data.size) {
                if (data[index] == '\n'.code.toByte()) return index
            }
            return -1
        }

        /**
         * The receipt [line] carries, or null when it carries none.
         *
         * A line that is not JSON, or that is JSON of another schema, is
         * not a receipt: the child's output holds more than one document
         * and only one of them is about the launch. A line that claims the
         * receipt schema but is not a receipt the producer writes is
         * [ServiceLaunchReceipt.Invalid]: the launch is refused on it
         * instead of waiting for a receipt that will not come.
         *
         * The reading itself is the producer's own [LaunchReceipt.decode],
         * so the shape written and the shape believed cannot drift apart.
         */
        fun parseLaunchReceipt(line: String): ServiceLaunchReceipt? =
            when (val decoded = LaunchReceipt.decode(line)) {
                LaunchReceiptDecode.NotAReceipt -> null
                LaunchReceiptDecode.InvalidReceipt -> ServiceLaunchReceipt.Invalid
                is LaunchReceiptDecode.Receipt -> decoded.receipt.toServiceReceipt()
            }

        /** This receipt as the watcher carries it, by the status it names. */
        fun LaunchReceipt.toServiceReceipt(): ServiceLaunchReceipt = when (val status = this.status) {
            is LaunchStatus.Launched -> ServiceLaunchReceipt.Launched(runId, correlationId, ownerId, startedAtMs)
            is LaunchStatus.Refused -> ServiceLaunchReceipt.Refused(status.reason)
        }
    }
}
