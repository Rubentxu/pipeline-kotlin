package dev.rubentxu.pipeline.v2.application

import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Path

/**
 * What loading the policy of the service produced.
 */
internal sealed interface ServePolicyReading {

    /** The authorizations and the declaration were read. */
    data class Read(
        val authorizations: ServiceAuthorizations,
        val declaration: ServiceRunDeclaration,
    ) : ServePolicyReading

    /** The policy could not be read, and the service does not start. */
    data class Refused(val error: CliError) : ServePolicyReading
}

/**
 * What the loading of the authorizations produced.
 */
internal sealed interface ServeAuthorizationsReading {

    /** The authorizations were read. */
    data class Read(val authorizations: ServiceAuthorizations) : ServeAuthorizationsReading

    /** The authorizations could not be read, and the service does not start. */
    data class Refused(val error: CliError) : ServeAuthorizationsReading
}

/**
 * What this service may start, and the record that backs the promise a key
 * makes.
 */
internal data class ServiceRunDeclaration(
    val scriptsRoot: Path?,
    val workspacesRoot: Path?,
    val deadlineMillis: Long,
    val startDeadlineMillis: Long,
    val maxSupervisedRuns: Int,
    val allowNetwork: Boolean,
    val registry: ServiceStartRegistry,
)

/**
 * What the reading of the declaration produced.
 */
internal sealed interface RunPolicyReading {

    /** The declaration was read. */
    data class Read(val declaration: ServiceRunDeclaration) : RunPolicyReading

    /** The declaration is not one the service can honour, and the service does not start. */
    data class Refused(val error: CliError) : RunPolicyReading
}

/**
 * The policy of the service, read from the files and flags the invocation names.
 *
 * The authorizations are read first and the record of the starts second:
 * a policy that is not a policy is refused before anything is composed, and
 * an authorization that cannot be read is the refusal the operator sees
 * even when the record of the starts is unreadable too. Neither material
 * is opened as a store here, and no socket is opened: this object only
 * reads the two files and translates what the flags already decided into
 * the declaration the composition receives. A refusal and an absence stay
 * apart —a record that is not there is an empty record, a record that is
 * there and cannot be read is a refusal, and a private-auth service with
 * no authorization on its standard input is refused by name.
 */
internal object ServePolicy {

    /**
     * The authorizations and the declaration, from the place the invocation names.
     *
     * @param invocation what the operator asked for, already decided by the parser.
     * @param err where a degradation of the record of the starts is told.
     * @param standardInput where a private-auth service reads its authorizations from.
     */
    fun load(
        invocation: ServeInvocation,
        err: PrintStream,
        standardInput: InputStream = System.`in`,
    ): ServePolicyReading {
        val authorizations = when (val loaded = loadServeAuthorizations(invocation, standardInput)) {
            is ServeAuthorizationsReading.Read -> loaded.authorizations
            is ServeAuthorizationsReading.Refused -> return ServePolicyReading.Refused(loaded.error)
        }
        val declaration = when (val loaded = loadRunDeclaration(invocation, err)) {
            is RunPolicyReading.Read -> loaded.declaration
            is RunPolicyReading.Refused -> return ServePolicyReading.Refused(loaded.error)
        }
        return ServePolicyReading.Read(authorizations, declaration)
    }

    /**
     * The authorizations, read from the place the invocation names.
     *
     * The profile decides the source, and the two profiles do not mix: a profile
     * that keeps the authorization off the disk cannot read it from the disk, so
     * the parser has already refused that combination before anything is read.
     * A private-auth service with no authorization on its standard input has no
     * boundary at all, and is refused by name.
     */
    private fun loadServeAuthorizations(
        invocation: ServeInvocation,
        standardInput: InputStream,
    ): ServeAuthorizationsReading {
        val reading = when (invocation.profile) {
            ServiceTrustProfile.TrustedLocal ->
                ServiceAuthorizationStore.ofFile(
                    invocation.authorizationPath,
                    owned = !invocation.authorizationFileNamed,
                )

            ServiceTrustProfile.PrivateAuth ->
                ServiceAuthorizationStore.readStandardInput(standardInput)
        }
        return when (reading) {
            is ServiceAuthorizationsReading.Read ->
                if (reading.authorizations.isEmpty() && invocation.profile == ServiceTrustProfile.PrivateAuth) {
                    ServeAuthorizationsReading.Refused(
                        CliError.ServiceUnavailable(
                            ServiceStartupRefusal.NoAuthorizationOnStandardInput.reason,
                            "the private-auth profile needs at least one authorization on the standard input",
                        ),
                    )
                } else {
                    ServeAuthorizationsReading.Read(ServiceAuthorizations.of(reading.authorizations))
                }

            is ServiceAuthorizationsReading.Refused ->
                ServeAuthorizationsReading.Refused(
                    CliError.ServiceUnavailable(
                        ServiceStartupRefusal.AuthorizationsRefused.reason,
                        reading.detail,
                    ),
                )
        }
    }

    /**
     * The record of the starts, read next to the socket the invocation names.
     *
     * The declaration itself —directories, deadlines, budget, network— was
     * decided by the parser; what is loaded here is the one piece of it that
     * lives on disk, because a record of the starts that cannot be read is a
     * promise that cannot be kept: a service that forgot its promises would
     * start a second run for a key it already answered.
     */
    private fun loadRunDeclaration(invocation: ServeInvocation, err: PrintStream): RunPolicyReading {
        val directory = invocation.socketAbsolute.parent
            ?: return RunPolicyReading.Refused(
                CliError.ServiceUnavailable(
                    ServiceStartupRefusal.SocketPathUnavailable.reason,
                    "the socket has no directory: ${invocation.socketAbsolute}",
                ),
            )
        val registry = when (
            val read = ServiceStartRegistry.read(
                directory.resolve(ServiceStartRegistry.FILE_NAME),
                // The degradation of the promise a key makes is said to the
                // OPERATOR, in the channel the operator already reads: the log
                // of the service. A record that degraded in silence would leave a
                // broken promise with nobody looking after it.
                ServiceStartDiagnostics { degradation -> err.println(degradation.describe()) },
            )
        ) {
            is ServiceStartRegistryReading.Read -> read.registry
            is ServiceStartRegistryReading.Refused -> return RunPolicyReading.Refused(
                CliError.ServiceUnavailable(ServiceStartupRefusal.StartsRecordRefused.reason, read.detail),
            )
        }

        return RunPolicyReading.Read(
            ServiceRunDeclaration(
                scriptsRoot = invocation.scriptsRoot,
                workspacesRoot = invocation.workspacesRoot,
                deadlineMillis = invocation.deadlineMillis,
                startDeadlineMillis = invocation.startDeadlineMillis,
                maxSupervisedRuns = invocation.maxSupervisedRuns,
                allowNetwork = invocation.allowNetwork,
                registry = registry,
            ),
        )
    }
}
