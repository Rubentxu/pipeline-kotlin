package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.events.durable.EventStorePurpose
import dev.rubentxu.pipeline.v2.runtime.NoopPipelineTelemetry
import dev.rubentxu.pipeline.v2.runtime.PipelineTelemetry
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * What the composition of the service produced before it could serve.
 */
internal sealed interface ServeComposition {

    /**
     * The service is composed and it can serve.
     *
     * It owns everything it opened: [close] gives it back, in the order that lets the last
     * reader finish before what it reads from is closed.
     */
    data class Composed(
        val server: ServiceServer,
        val supervisor: ServiceRunSupervisor,
        val store: dev.rubentxu.pipeline.v2.events.durable.SqliteEventStore,
        val storePurpose: EventStorePurpose,
        val authorizationCount: Int,
        val credentials: CredentialProvider?,
        val telemetry: PipelineTelemetry = NoopPipelineTelemetry,
    ) : ServeComposition {

        private val telemetryClosed = AtomicBoolean(false)

        private val serverClosed = AtomicBoolean(false)

        private val storeClosed = AtomicBoolean(false)

        private val credentialsClosed = AtomicBoolean(false)

        /** The store failure the drain could not throw to anyone: the next closing tells it, once. */
        private val drainedStoreFailure = AtomicReference<Throwable?>(null)

        /**
         * The lock that serializes two closings arriving at once.
         *
         * The shutdown hook and the end of the verb can both close the
         * service in the same moment. Without the lock, both would walk
         * the pieces in parallel and the second could reach the store
         * while the first is still stopping the children; with it, the
         * second waits and then finds every piece already given back.
         */
        private val closeLock = Any()

        init {
            // The store is also released by the drain itself: when the
            // last supervised child or the last revoked reservation ends
            // after a closing already ran its budget out, the supervisor
            // tells the drain and the store is given back then —once,
            // through the same CAS the closing uses.
            supervisor.whenDrained {
                try {
                    closeStoreOnce()
                } catch (failure: Exception) {
                    drainedStoreFailure.set(failure)
                }
            }
        }

        /**
         * Stops the server, then the children it supervises, then the store, then the credential
         * provider, and the telemetry LAST: the requests that were answered while the service was
         * stopping are the last thing it has to export. Idempotent in every piece it closes.
         *
         * The telemetry is closed ONCE even when the shutdown hook and the end of the verb both
         * close the service: closing an exporter twice reports a loss that did not happen.
         *
         * ## A piece that fails does not skip the pieces behind it
         *
         * Each piece is attempted on its own, and its outcome is consumed before the
         * telemetry is closed: what failed is told apart by step in a
         * [ServeCompositionCloseException] thrown once the telemetry has been given
         * back —first failure as cause, the rest as suppressed. Only the closing that
         * attempted a piece can tell its failure, and every piece is attempted once.
         *
         * ## The store is not closed while a child still lives
         *
         * A watcher thread that outlived the shutdown budget may still
         * write the terminal of its run in the store. Closing the store
         * under it would write against a closed store, so the store is
         * left open and a closing asked again later closes it when no
         * child thread lives any more. The other pieces do not wait for
         * that: they are given back in this same closing.
         *
         * The same holds for a start still in flight before its child
         * exists: its reservation is counted by the supervisor until the
         * launch gate revokes it or the child takes it, so the store is
         * released only when no reservation is pending either. And when
         * the last child or reservation ends after this closing already
         * returned, the supervisor tells the drain and the store is
         * released by that ending —once, without another closing.
         *
         * @throws ServeCompositionCloseException when any step of this closing failed.
         */
        fun close() {
            synchronized(closeLock) {
                val failures = mutableListOf<ServeCompositionCloseFailure>()
                drainedStoreFailure.getAndSet(null)?.let { failures += ServeCompositionCloseFailure("store", it) }
                fun attempt(step: String, action: () -> Unit) {
                    try {
                        action()
                    } catch (failure: Exception) {
                        failures += ServeCompositionCloseFailure(step, failure)
                    }
                }
                if (serverClosed.compareAndSet(false, true)) attempt("server") { server.close() }
                attempt("supervisor") { supervisor.close() }
                attempt("store") {
                    if (!supervisor.hasLiveSupervisedChildren() && !supervisor.hasPendingStartup()) {
                        closeStoreOnce()
                    }
                }
                if (credentialsClosed.compareAndSet(false, true)) {
                    attempt("credentials") { credentials?.close() }
                }
                if (telemetryClosed.compareAndSet(false, true)) attempt("telemetry") { telemetry.close() }
                if (failures.isNotEmpty()) throw ServeCompositionCloseException(failures)
            }
        }

        /**
         * Releases the store, exactly once.
         *
         * Asked by the closing when nothing accepted is left, and by the
         * drain telling when the last accepted work ends after the
         * closing already returned: the CAS is the single fact both paths
         * share, so the store is closed once however they interleave.
         */
        private fun closeStoreOnce() {
            if (storeClosed.compareAndSet(false, true)) store.close()
        }
    }

    /** The service cannot be composed, and this says why. */
    data class Refused(val exit: CliExit) : ServeComposition
}

/**
 * One step of the closing of the composed service that failed: its phase and its cause.
 *
 * Only [kind] —the simple name of the cause's class— may travel into a diagnosis; a
 * catcher receives the cause itself as cause or suppressed, never by its message.
 */
internal data class ServeCompositionCloseFailure(
    val step: String,
    val cause: Throwable,
) {

    /** The simple name of the cause's class: the only part of it a diagnosis repeats. */
    val kind: String get() = cause.javaClass.simpleName
}

/**
 * The closing of the composed service reached every step and some of them failed.
 *
 * The first failure's cause is the cause a catcher sees first; the rest travel as
 * suppressed. The message is fixed: nothing read from the machine travels in it.
 */
internal class ServeCompositionCloseException(
    val failures: List<ServeCompositionCloseFailure>,
) : RuntimeException("the service could not be closed cleanly", failures.first().cause) {

    init {
        require(failures.isNotEmpty()) { "a failed closing names at least one step" }
        failures.drop(1).forEach { addSuppressed(it.cause) }
    }
}

/**
 * The lifetime of the composed service: from the composed service and the
 * shutdown signal to the exit the verb ends with.
 *
 * The composed service owns everything it opened and gives it back through
 * its single closing; this object installs the hook that asks for that
 * closing when the process is stopped from outside, prints what the service
 * serves, serves until it stops serving, and asks for the same closing on
 * the way out. The hook and the way out can both ask for the closing in the
 * same moment: the composed service serializes them, and every piece is
 * given back exactly once.
 */
internal object ServeLifetime {

    /**
     * Serves until the operator stops the process.
     *
     * ## Why the hook closes EVERYTHING the service opened
     *
     * The server, the children it supervises and the store it reads. A signal
     * does not run the `finally` below —the JVM leaves through the hook and the
     * process ends— so a hook that only closed the server would leave the
     * children of the supervised runs behind, and a run that outlives the
     * service that started it is a run nobody is watching.
     */
    fun serveUntilStopped(
        service: ServeComposition.Composed,
        substrate: ServeSubstrate,
        profile: ServiceTrustProfile,
        authorizationPath: Path,
        policy: ServiceRunDeclaration,
        out: PrintStream,
        sessions: ServeSessionModes,
    ): CliExit {
        val server = service.server
        val shutdown = Thread({
            try {
                service.close()
            } catch (failure: ServeCompositionCloseException) {
                reportCloseFailures(failure, System.err)
            }
        }, "pipelinek-service-shutdown")
        Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            out.println("pipelinek service listening on ${substrate.socketPath}")
            ServeMessages.boundaryLines(profile, authorizationPath, service.authorizationCount, sessions)
                .forEach { line -> out.println(line) }
            ServeMessages.runsLines(policy).forEach { line -> out.println(line) }
            ServeMessages.substrateLines(service.storePurpose).forEach { line -> out.println(line) }
            server.serve()
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown)
            } catch (_: IllegalStateException) {
                // The JVM is already shutting down, and the hook is running or
                // has run. Removing it is a courtesy, not a requirement.
            }
            service.close()
        }
        return CliExit.Success("the service stopped")
    }

    /** Tells the steps of a failed closing by step and kind: no failure message travels. */
    fun reportCloseFailures(failure: ServeCompositionCloseException, err: PrintStream) {
        ServeMessages.closeFailureLines(failure.failures).forEach { line -> err.println(line) }
    }
}
