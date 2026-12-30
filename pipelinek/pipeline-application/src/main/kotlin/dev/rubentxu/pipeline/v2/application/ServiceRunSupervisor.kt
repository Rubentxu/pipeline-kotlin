package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.service.ServiceProviderReference
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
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
internal const val STATE_SLICE_MILLIS: Long = 25L
internal const val MAX_STATE_SLICES: Int = 400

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
internal fun awaitMonitorState(monitor: Any, reached: () -> Boolean): Boolean {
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
    private val command: ServiceCommand,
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
    /**
     * How a child thread is started.
     *
     * It is a VALUE so that a test can fail the start of the thread and watch the slot, the
     * broker and the key of a launch that never transferred go back exactly once.
     */
    private val startChildThread: (Thread) -> Unit = { thread -> thread.start() },
) : ServiceRunStarter, ServiceRunEnder, AutoCloseable {

    init {
        require(shutdownWaitMillis >= 0L) { "the shutdown wait cannot be negative" }
    }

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
     * How many supervised runs are alive right now.
     *
     * It is the state of the budget, and it is readable so that a test can
     * tell a budget that gives its slot back from one that leaks it: a
     * counter that is only observable through its effect is a counter whose
     * leak no test can see.
     */
    internal fun supervisedRunsInFlight(): Int = childSupervisor.supervisedRunsInFlight()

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
    internal fun hasLiveSupervisedChildren(): Boolean = childSupervisor.hasLiveSupervisedChildren()

    /**
     * Whether a start is still in flight before its child thread exists.
     *
     * Such a start may still turn into a child that writes, so whoever
     * closes the store asks this beside [hasLiveSupervisedChildren]: a
     * closing supervisor revokes the reservation at its launch gate, and
     * only a reservation still counted here gets to decide whether the
     * store may be released yet.
     */
    internal fun hasPendingStartup(): Boolean = admissionLifecycle.hasPendingStartup()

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
        admissionLifecycle.whenDrained(action)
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
     * The training and the publishing of the shared class archive.
     *
     * The state of the archive --whether a child is training it, and whether
     * it is already trained-- lives there with the file effects that settle
     * it, and this supervisor only asks it for the file a training child
     * writes and tells it, when a child ends, to publish what that child wrote.
     */
    private val archivePublisher = ArchivePublisher(sharedArchive = command.sharedArchive)

    /**
     * Whether the archive of the distribution is already trained.
     *
     * The fact is here for the rows that wait for the training to be over:
     * the archive is published a moment BEFORE this flag is set, and a row
     * that read the file and started a run in that window would ask a child
     * to train an archive that is already trained.
     */
    internal val archiveIsTrained: Boolean
        get() = archivePublisher.isTrained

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
        trainingArchiveFor = archivePublisher::trainingArchiveFor,
    )

    /**
     * The children this service launches and watches, from a prepared launch to the end of
     * the child: the slot of the budget, the thread, the index by the run's own id and the
     * closing that runs when the child is over. This supervisor only asks it to start a run,
     * to end one and what its budget and its threads say; the preparation above stays the
     * only preparation, and the ownership of a launch still settles its slot, broker and key
     * exactly once each.
     */
    private val childSupervisor = ChildSupervisor(
        port = port,
        registry = registry,
        limits = limits,
        preparation = preparation,
        archivePublisher = archivePublisher,
        closer = closer,
        recordCleanupFailure = { failure -> recordCleanupFailure(failure) },
        startChildThread = startChildThread,
    )

    /**
     * The admission of the children: their startup reservations, the closing and the drain.
     *
     * A start reserves its place while the admission is open and is revoked at the launch
     * gate when it is not; a closing moves the admission open to closing before it joins
     * anything, and the last accepted work to end moves it closing to closed. The live
     * children are asked of the child supervisor's own thread set.
     */
    private val admissionLifecycle: AdmissionLifecycle
        get() = childSupervisor.admissionLifecycle

    /**
     * Waits until no supervised run is in flight, in slices. False when the bound
     * of slices runs out first, so a wait on a state that never arrives fails
     * instead of hanging.
     */
    internal fun awaitNoSupervisedRunInFlight(): Boolean = childSupervisor.awaitNoSupervisedRunInFlight()

    /**
     * Waits until the archive is trained. The flag is set after the archive is
     * published, so the file already holds what the training child wrote.
     * False when the bound of slices runs out first.
     */
    internal fun awaitArchiveTrained(): Boolean = archivePublisher.awaitTrained()

    /**
     * Waits until the training episode is over: the archive published, or the
     * child gone and its file removed. False when the bound of slices runs out.
     */
    internal fun awaitArchiveTrainingSettled(): Boolean = archivePublisher.awaitTrainingSettled()

    /**
     * Starts the run [request] asks for.
     *
     * The preparation —checks, claim, admission, provider resolution, and
     * after a slot of the budget is taken, directory, snapshots, broker and
     * argv— is [ServiceStartPreparation]'s, and its order is the contract
     * there. What stays here is the reservation of the admission and the
     * delegation: taking the slot, launching the child in its thread, and
     * believing the receipt that proves the run owns itself are the child
     * supervisor's, from the prepared launch to the end of the child.
     *
     * ## What the answer proves
     *
     * That a run EXISTS and OWNS ITSELF: the child took its lease and
     * printed the receipt that says so, and the receipt carries the
     * correlation this request gave it. A receipt that belongs to another
     * request is not evidence of anything, and it is refused.
     */
    override fun start(request: ServiceStartRequest): ServiceStartOutcome {
        val reservation = admissionLifecycle.reserve() ?: return ServiceStartOutcome.Refused(
            ServiceRefusal.RunStartRefused(
                "the-service-is-closing",
                "the service is stopping; the run was not started",
            ),
        )
        try {
            return childSupervisor.startReserved(request, reservation)
        } finally {
            reservation.release()
        }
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
    override fun end(runId: String): Boolean = childSupervisor.end(runId)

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
            admissionLifecycle.beginClosing()
            val deadline = monotonicMillis() + shutdownWaitMillis
            childSupervisor.liveJobsSnapshot().forEach { it.cancel() }
            var interrupted = false
            for (thread in childSupervisor.liveThreadsSnapshot()) {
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
            childSupervisor.liveThreadsSnapshot().filter { it.isAlive }.forEach { survivor ->
                survivor.interrupt()
                recordCleanupFailure(CleanupFailure("shutdown-wait", survivorKind))
            }
            if (!interrupted && admissionLifecycle.hasPendingStartup()) {
                val drained = admissionLifecycle.awaitReservationsDrained(deadline) { waitedDeadline ->
                    shutdownRemainingMillis(waitedDeadline, monotonicMillis())
                }
                if (drained == AdmissionLifecycle.ReservationDrain.Interrupted) {
                    interrupted = true
                }
            }
            val pendingKind = if (interrupted) "InterruptedException" else "ShutdownDeadlineExceeded"
            val stillPending = admissionLifecycle.pendingStartupCount()
            repeat(stillPending) {
                recordCleanupFailure(CleanupFailure("shutdown-wait", pendingKind))
            }
            if (interrupted) Thread.currentThread().interrupt()
            admissionLifecycle.fireOnDrainedIfDrained()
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
