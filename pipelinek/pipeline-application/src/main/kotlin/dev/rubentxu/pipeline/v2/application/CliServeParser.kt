package dev.rubentxu.pipeline.v2.application

import java.nio.file.Path
import java.nio.file.Paths

/**
 * The request `serve` accepted, read once.
 *
 * Every value the composition and the lifecycle need is named here, already
 * decided: the paths the operator named, normalized; the profile; the file
 * the authorizations come from; and the declaration of what the service may
 * start. Whoever reads this value does not read the command line again.
 *
 * @property authorizationFileNamed whether the operator named the file, which
 *   decides if the service owns it (and writes it) or merely reads it.
 */
internal data class ServeInvocation(
    val dbPath: String,
    val dbAbsolute: Path,
    val controlRoot: String,
    val controlAbsolute: Path,
    val controlRootPath: Path,
    val socketPath: String,
    val socketAbsolute: Path,
    val profile: ServiceTrustProfile,
    val authorizationPath: Path,
    val authorizationFileNamed: Boolean,
    val scriptsRoot: Path?,
    val workspacesRoot: Path?,
    val deadlineMillis: Long,
    val startDeadlineMillis: Long,
    val maxSupervisedRuns: Int,
    val allowNetwork: Boolean,
    val credentialSessions: Boolean,
    val toolSessions: Boolean,
)

/**
 * What reading the request produced.
 */
internal sealed interface ServeParseResult {

    /** The request was understood, and this is what it asked for. */
    data class Parsed(val invocation: ServeInvocation) : ServeParseResult

    /** The request was refused, and this is why. Nothing was opened. */
    data class Rejected(val error: CliError) : ServeParseResult
}

/**
 * Reads the arguments of `serve` and decides what they mean.
 *
 * ## Why this decides everything decidable without the world
 *
 * Admission, the required options, the trust profile, the paths the socket
 * may not be, the numbers of the declaration and the opt-in flags are all a
 * function of the argument array alone. Deciding them here —before a single
 * file is opened— means an invalid request starts nothing, and means the
 * decision can be tried without a process, a socket or a store.
 *
 * The socket may not BE a file the service reads: a socket that is the store
 * would make the store not a store, and a socket that is the file of the
 * authorizations would put the secret and the door in the same inode. The
 * socket living NEXT TO the material is not refused: the natural layout of
 * an operator —store, control root and socket in one directory— goes through.
 *
 * ## Why the refusals are values and not sentences
 *
 * The words are written once, in [toCliExit]; this parser hands the error
 * over unchanged and the verb renders it. A parser that printed would be a
 * second rendering of the same fact, free to disagree with the first.
 *
 * What this does NOT do: read the authorizations or the record of the
 * starts. Those are the world, and loading them belongs to the verb, after
 * the request has been understood.
 */
internal object CliServeParser {

    fun parse(args: Array<out String>): ServeParseResult {
        val accepted = when (
            val admission = CliOptionAdmission.admit(args.toList().toTypedArray(), SERVE_REQUEST)
        ) {
            is CliAdmission.Rejected -> return ServeParseResult.Rejected(admission.error)
            is CliAdmission.Admitted -> admission
        }
        val dbPath = accepted.values["--db"]
            ?: return missing("--db <path>", "to read the durable event store")
        val controlRoot = accepted.values["--control-root"]
            ?: return missing("--control-root <path>", "to read the Output Plane")
        val socketPath = accepted.values["--socket"]
            ?: return missing("--socket <path>", "to name the socket the service listens on")

        val socketAbsolute = Path.of(socketPath).toAbsolutePath().normalize()
        val dbAbsolute = Path.of(dbPath).toAbsolutePath().normalize()
        val controlAbsolute = Path.of(controlRoot).toAbsolutePath().normalize()

        val profile = accepted.values["--trust-profile"]?.let { word ->
            ServiceTrustProfile.parse(word)
                ?: return startupRefusal(
                    ServiceStartupRefusal.TrustProfileUnknown,
                    "the trust profile is not one this build serves: '$word'",
                )
        } ?: ServiceTrustProfile.TrustedLocal

        if (socketAbsolute == dbAbsolute || socketAbsolute == controlAbsolute) {
            return startupRefusal(
                ServiceStartupRefusal.SocketPathIsReserved,
                "the socket would be a file the service reads: $socketAbsolute",
            )
        }

        val namedFile = accepted.values["--authorization-file"]
        if (namedFile != null && profile == ServiceTrustProfile.PrivateAuth) {
            return startupRefusal(
                ServiceStartupRefusal.AuthorizationFileRefusedByTheProfile,
                "the private-auth profile reads the authorizations from the standard input, " +
                    "and --authorization-file names a file",
            )
        }
        val authorizationPath = namedFile?.let { Path.of(it) }
            ?: socketAbsolute.parent?.resolve(ServiceAuthorizationStore.OWNED_FILE_NAME)
            ?: return startupRefusal(
                ServiceStartupRefusal.SocketPathUnavailable,
                "the socket has no directory: $socketAbsolute",
            )
        if (socketAbsolute == authorizationPath.toAbsolutePath().normalize()) {
            return startupRefusal(
                ServiceStartupRefusal.SocketPathIsReserved,
                "the socket would be the file of the authorizations: $socketAbsolute",
            )
        }

        val deadlineMillis = when (
            val reading = positiveLong(
                accepted.values["--run-deadline-ms"],
                DEFAULT_RUN_DEADLINE_MILLIS,
            ) { text ->
                "the deadline of a supervised run is a positive number of milliseconds: '$text'"
            }
        ) {
            is PositiveReading.Value -> reading.value
            is PositiveReading.Refused -> return ServeParseResult.Rejected(reading.error)
        }
        val startDeadlineMillis = when (
            val reading = positiveLong(
                accepted.values["--start-deadline-ms"],
                DEFAULT_START_DEADLINE_MILLIS,
            ) { text -> "the deadline of a start is a positive number of milliseconds: '$text'" }
        ) {
            is PositiveReading.Value -> reading.value
            is PositiveReading.Refused -> return ServeParseResult.Rejected(reading.error)
        }
        val maxSupervisedRuns = when (
            val reading = positiveInt(
                accepted.values["--max-supervised-runs"],
                DEFAULT_MAX_SUPERVISED_RUNS,
            ) { text -> "the budget of supervised runs is a positive number: '$text'" }
        ) {
            is PositiveReading.Value -> reading.value
            is PositiveReading.Refused -> return ServeParseResult.Rejected(reading.error)
        }

        return ServeParseResult.Parsed(
            ServeInvocation(
                dbPath = dbPath,
                dbAbsolute = dbAbsolute,
                controlRoot = controlRoot,
                controlAbsolute = controlAbsolute,
                controlRootPath = Paths.get(controlRoot),
                socketPath = socketPath,
                socketAbsolute = socketAbsolute,
                profile = profile,
                authorizationPath = authorizationPath,
                authorizationFileNamed = namedFile != null,
                scriptsRoot = accepted.values["--scripts"]?.let { Path.of(it).toAbsolutePath().normalize() },
                workspacesRoot = accepted.values["--workspaces"]?.let { Path.of(it).toAbsolutePath().normalize() },
                deadlineMillis = deadlineMillis,
                startDeadlineMillis = startDeadlineMillis,
                maxSupervisedRuns = maxSupervisedRuns,
                allowNetwork = accepted.flags.contains("--run-allow-network"),
                credentialSessions = accepted.flags.contains("--credential-sessions"),
                toolSessions = accepted.flags.contains("--tool-sessions"),
            ),
        )
    }

    private fun missing(argument: String, why: String): ServeParseResult.Rejected =
        ServeParseResult.Rejected(CliError.MissingRequiredArgument(argument, why))

    private fun startupRefusal(refusal: ServiceStartupRefusal, detail: String): ServeParseResult.Rejected =
        ServeParseResult.Rejected(CliError.ServiceUnavailable(refusal.reason, detail))
}

/**
 * What reading a positive number of the declaration produced.
 */
private sealed interface PositiveReading<out T> {

    /** The number, or the default when the operator did not say. */
    data class Value<T>(val value: T) : PositiveReading<T>

    /** The text was there and was not a positive number. */
    data class Refused(val error: CliError) : PositiveReading<Nothing>
}

private fun positiveLong(text: String?, fallback: Long, detail: (String) -> String): PositiveReading<Long> =
    if (text == null) {
        PositiveReading.Value(fallback)
    } else {
        text.toLongOrNull()?.takeIf { it > 0L }?.let { PositiveReading.Value(it) }
            ?: PositiveReading.Refused(
                CliError.ServiceUnavailable(ServiceStartupRefusal.RunPolicyRefused.reason, detail(text)),
            )
    }

private fun positiveInt(text: String?, fallback: Int, detail: (String) -> String): PositiveReading<Int> =
    if (text == null) {
        PositiveReading.Value(fallback)
    } else {
        text.toIntOrNull()?.takeIf { it > 0 }?.let { PositiveReading.Value(it) }
            ?: PositiveReading.Refused(
                CliError.ServiceUnavailable(ServiceStartupRefusal.RunPolicyRefused.reason, detail(text)),
            )
    }
