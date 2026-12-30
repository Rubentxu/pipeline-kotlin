package dev.rubentxu.pipeline.v2.application

import java.io.PrintStream
import java.nio.file.Path

/**
 * The usage the `serve` verb prints when its request is refused.
 */
internal const val SERVE_USAGE: String =
    "Usage: pipelinek serve --db <path> --control-root <path> --socket <path> " +
        "[--trust-profile <trusted-local|private-auth>] [--authorization-file <path>] " +
        "[--scripts <dir>] [--workspaces <dir>] " +
        "[--run-deadline-ms <n>] [--start-deadline-ms <n>] " +
        "[--run-allow-network] [--max-supervised-runs <n>] [--credential-sessions] [--tool-sessions]"

/**
 * The requests `serve` accepts.
 *
 * All three options carry a value and all three are REQUIRED: the service
 * reads the substrate the operator names and it listens where the operator
 * says, and a default for any of them would be a service serving something
 * the operator did not choose.
 *
 * `--db` and `--control-root` are tokens the shared parser also knows, so the
 * shared parser's arity for them is the one this table has to agree with.
 * `--socket` belongs to this verb alone: no other form of this CLI names a
 * socket.
 *
 * `--trust-profile` and `--authorization-file` also belong to this verb alone,
 * and their names say what they are: the profile names WHERE the
 * authorizations are read from, and the file names the file they are read
 * from when the profile reads a file. They are OPTIONAL, and the defaults are
 * the ones the profile says: `trusted-local`, and the file the service owns
 * next to its socket. The profile is a closed vocabulary of TWO words —
 * `trusted-local` and `private-auth` — and the usage line names them, so an
 * operator who asks for a third one is told which ones this build serves
 * instead of guessing which one he misspelled.
 *
 * The last five are the DECLARATION of what the service may start: the
 * directory of the scripts it may run, the directory of the workspaces it
 * may name, the deadline of a supervised run, whether a supervised run may
 * reach the network, and how many of them the service watches at once.
 * Without `--scripts` the service starts and cannot start runs: a service
 * that could run whatever it is asked to run would not be a service with a
 * boundary, it would be a command line with a socket in front of it.
 *
 * `--start-deadline-ms` is the SIXTH of that declaration, and it is the
 * deadline of the START and not of the run: it says how long the service
 * waits for a child to take its lease. It is separate because the two
 * deadlines govern two different things and only one of them is about the
 * life of the run.
 *
 * `--credential-sessions` is the opt-in of the CREDENTIAL sessions, and it
 * is the only mode in which a run may ask a connected controller for a
 * credential. Without it the service answers `credential.provider.*` with a
 * refusal and refuses any start that names a credential provider: a
 * capability nobody asked for is not opened by accident.
 *
 * `--tool-sessions` is the opt-in of the TOOL sessions, and it is the only
 * mode in which a run may ask a connected controller for a tool release.
 * Without it the service answers `tool.provider.*` with a refusal that names
 * the missing capability and refuses any start that names a tool provider:
 * a capability nobody asked for is not opened by accident, and a client can
 * tell a service without it from one that merely refused its session. The
 * sealed composition is the one exception: opened with the credential
 * sessions, the service serves the tool sessions too, because a sealed run
 * asks its own controller for the tools its environments pin exactly as it
 * asks for the tools it pins at the top level — a sealed service without
 * them could only refuse those runs before they started, or let their
 * children resolve the tools from the installations of this machine.
 *
 * ## Why the opt-in CLOSES the local store
 *
 * Because the two sources of credentials are mutually exclusive by
 * construction, and the one that loses is the one the operator did not name.
 * With the opt-in the service does NOT open the local store at all: the
 * broker of every run is opened with no provider behind it, so a run whose
 * controller denies, vanishes or is late is denied, and the credential is
 * never looked up in a store the operator may not have meant to open. The
 * alternative considered and rejected: opening both and preferring the
 * controller — it would make the failure of a controller SILENTLY fall back
 * to a secret on disk, which is the exact thing this capability promises
 * not to do.
 */
internal val SERVE_REQUEST: CliRequest = CliRequest(
    options = listOf(
        CliOption("--db", takesValue = true),
        CliOption("--control-root", takesValue = true),
        CliOption("--socket", takesValue = true),
        CliOption("--trust-profile", takesValue = true),
        CliOption("--authorization-file", takesValue = true),
        CliOption("--scripts", takesValue = true),
        CliOption("--workspaces", takesValue = true),
        CliOption("--run-deadline-ms", takesValue = true),
        CliOption("--start-deadline-ms", takesValue = true),
        CliOption("--run-allow-network", takesValue = false),
        CliOption("--max-supervised-runs", takesValue = true),
        CliOption("--credential-sessions", takesValue = false),
        CliOption("--tool-sessions", takesValue = false),
    ),
)

/**
 * How long a supervised run may live, when the operator does not say.
 *
 * One hour: long enough for a build, short enough that a run that hangs
 * does not hold a slot of the budget for ever.
 */
internal const val DEFAULT_RUN_DEADLINE_MILLIS: Long = 3_600_000L

/**
 * How many runs the service watches at once, when the operator does not say.
 */
internal const val DEFAULT_MAX_SUPERVISED_RUNS: Int = 4

/**
 * How long the service waits for a child to take its lease, when the
 * operator does not say.
 *
 * Thirty seconds: long enough for a JVM to start and a script to compile,
 * short enough that a child that never owns itself does not hold a slot of
 * the budget for long. It is a CONSTANT of the product and not of the
 * operator's machine — a machine that is slower than this needs
 * `--start-deadline-ms`, because a child that is killed for being slow is a
 * child the service refused to start.
 */
internal const val DEFAULT_START_DEADLINE_MILLIS: Long = 30_000L

/**
 * The directory, next to the socket, where the supervised runs are watched.
 *
 * It is the operator's: the port writes each child's result there, and the
 * child's error output goes next to it. The service does not read those
 * files for its answers — it reads the run's own facts from the store.
 */
internal const val SUPERVISION_DIRECTORY: String = "supervisions"

/**
 * The directory, next to the socket of the service, below which every supervised run gets the
 * directory of its credential broker.
 */
internal const val BROKERS_DIRECTORY: String = "brokers"

/**
 * The class the child process is launched with.
 *
 * The same class the operator launches: a run started over the socket is a
 * run of the same product, run the same way, and not a second entry point
 * that could drift from it.
 */
internal const val SERVICE_MAIN_CLASS: String = "dev.rubentxu.pipeline.v2.application.MainKt"

/**
 * `serve` — the local service over a Unix domain socket.
 *
 * ## What this verb does
 *
 * It composes the substrate the operator named, binds the socket it named,
 * and answers requests until the operator stops the process. It is the ONE
 * verb of this CLI that occupies the process: it does not answer and end, it
 * answers and keep listening.
 *
 * ## Why the substrate is REQUIRED and never created
 *
 * `--db` and `--control-root` have no default, the same way `inspect --state`
 * has none: the service reads EXACTLY the substrate the operator names, so
 * what the socket says about a run is comparable with what the command line
 * says about the same run over the same inputs. And the verb does not create
 * the control root: a read-only service that creates the tree it is about to
 * read is a service that writes, and the tree it writes is not the tree it
 * was asked to read.
 *
 * ## Why the process ends when the operator stops it
 *
 * There is no daemon here: `serve` is a process the operator starts on
 * purpose, and it ends when the operator ends it. The socket it created is
 * deleted on the way out, and a socket that survives a crash is found by the
 * next start and judged for what it is.
 */
internal fun runServeVerb(args: Array<String>, out: PrintStream, err: PrintStream): CliExit {
    // Parse: what the operator asked for, decided without opening anything.
    // A request refused here starts nothing.
    val invocation = when (val parsed = CliServeParser.parse(args)) {
        is ServeParseResult.Rejected -> return refuseServeRequest(parsed.error, err)
        is ServeParseResult.Parsed -> parsed.invocation
    }

    // Load: the authorizations and the record of the starts, from the world
    // the invocation names. Both are refused before anything is composed,
    // because a policy that is not a policy has to be refused before anything
    // is opened.
    val (authorizations, policy) = when (val loaded = ServePolicy.load(invocation, err)) {
        is ServePolicyReading.Read -> loaded.authorizations to loaded.declaration
        is ServePolicyReading.Refused -> return refuseServeRequest(loaded.error, err)
    }

    // Compose: the substrate, the doors and the socket, over what was read.
    // The opt-ins travel with the invocation, and the composition is told what
    // the service may do: the verb reads what the operator asked for.
    val substrate = ServeSubstrate(
        dbPath = invocation.dbPath,
        dbAbsolute = invocation.dbAbsolute,
        controlRoot = invocation.controlRoot,
        controlAbsolute = invocation.controlAbsolute,
        controlRootPath = invocation.controlRootPath,
        socketAbsolute = invocation.socketAbsolute,
        socketPath = invocation.socketPath,
    )
    val composed = composeServiceToServe(
        substrate,
        policy,
        authorizations,
        SystemClock(),
        err,
        openings = ServeOpenings(
            credentialSessions = invocation.credentialSessions,
            toolSessions = invocation.toolSessions,
        ),
    )
    val service = when (composed) {
        is ServeComposition.Composed -> composed
        is ServeComposition.Refused -> return composed.exit
    }

    // Lifecycle: serve until stopped. The boundary says what the service
    // SERVES, and the sealed composition serves the tool sessions with the
    // credential ones: the mode is decided once, from the two opt-ins, and
    // the printed word follows the composition, not the flags.
    return try {
        ServeLifetime.serveUntilStopped(
            service,
            substrate,
            invocation.profile,
            invocation.authorizationPath,
            policy,
            out,
            ServeSessionModes.of(invocation.credentialSessions, invocation.toolSessions),
        )
    } catch (failure: ServeCompositionCloseException) {
        ServeLifetime.reportCloseFailures(failure, err)
        CliExit.RuntimeNotAvailable("the service could not be closed cleanly")
    }
}

/**
 * The substrate the service was told to use.
 *
 * The paths come in PAIRS because the service uses two of each: the name the
 * operator gave, which is what it prints and what it hands to the child, and
 * the absolute one, which is what it composes the stores with.
 */
internal data class ServeSubstrate(
    val dbPath: String,
    val dbAbsolute: Path,
    val controlRoot: String,
    val controlAbsolute: Path,
    val controlRootPath: Path,
    val socketAbsolute: Path,
    val socketPath: String,
) {

    /**
     * The directory the supervisions live in, next to the socket.
     *
     * It is derived HERE, once, because the supervisor writes the facts of a
     * run into it and the door that answers where the configuration of a run
     * came from has to look in the very same directory: two derivations would
     * be two names for one place.
     */
    val supervisionRoot: Path
        get() = requireNotNull(socketAbsolute.parent).resolve(SUPERVISION_DIRECTORY)
}

/**
 * Composes the substrate, the doors and the socket of the service.
 *
 * The opening itself belongs to [ServiceOpenings.compose]; this entry keeps the
 * public shape the verb and its consumers call.
 */
internal fun composeServiceToServe(
    substrate: ServeSubstrate,
    policy: ServiceRunDeclaration,
    authorizations: ServiceAuthorizations,
    clock: SystemClock,
    err: PrintStream,
    openings: ServeOpenings = ServeOpenings(),
): ServeComposition = ServiceOpenings.compose(substrate, policy, authorizations, clock, err, openings)

/**
 * Sweeps what earlier processes left below the brokers root and says what stayed.
 *
 * Called only once this process holds its socket, and from the one place both modes pass: a
 * factory sweeping its own root and a service with tool sessions and no factory sweeping the
 * same root are told apart by who sweeps, never by what is said. What stayed is reported by
 * count alone —no entry name, no path and nothing held below an entry travels into the line—
 * and a pass that removes everything stays silent, which is how the next start sees the
 * recovery. A service with neither a factory nor tool sessions sweeps nothing.
 *
 * @param factory the broker factory of this service, or null when it opened none.
 * @param brokersRoot the directory below which every lease of a run lives.
 * @param hasToolSessions whether this service serves tool sessions without a factory.
 * @param report where the one line about what stayed goes.
 */
internal fun sweepBrokerLeftovers(
    factory: RunBrokerFactory?,
    brokersRoot: Path,
    hasToolSessions: Boolean,
    report: (String) -> Unit,
) {
    val pending = when {
        factory != null -> factory.sweep()
        hasToolSessions -> RunBrokerLease.sweep(brokersRoot)
        else -> return
    }
    if (pending.isNotEmpty()) {
        report("broker leftovers pending: ${pending.size} (swept again at the next start)")
    }
}

/**
 * Prints why the service does not start and gives the exit that says so.
 *
 * The one rendering of a refusal the verb owns: the words first, then the
 * usage, then the exit the taxonomy declares for the error.
 */
private fun refuseServeRequest(error: CliError, err: PrintStream): CliExit {
    ServeMessages.refusalLines(error).forEach { line -> err.println(line) }
    return error.toCliExit()
}

/**
 * Prints the boundary the service declares when it starts.
 *
 * The words themselves belong to the messages of the service; this entry keeps the shape
 * its consumers already call, with the session opt-ins read as the mode they compose.
 */
internal fun describeBoundary(
    out: PrintStream,
    profile: ServiceTrustProfile,
    authorizationPath: Path,
    authorizationCount: Int,
    credentialSessions: Boolean,
    toolSessions: Boolean = false,
) {
    val sessions = ServeSessionModes.of(credentialSessions, toolSessions)
    ServeMessages.boundaryLines(profile, authorizationPath, authorizationCount, sessions)
        .forEach { line -> out.println(line) }
}

