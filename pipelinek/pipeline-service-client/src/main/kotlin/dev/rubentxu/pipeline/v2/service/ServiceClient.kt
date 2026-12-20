package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.events.identity.EventCursor
import dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeObservation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration

/**
 * The answer of the service, or the negative that stopped it.
 *
 * ## Why every negative is a CASE and not an exception
 *
 * A client that cannot connect, that reads a foreign line, that waits too
 * long, or that is refused by name, has FOUR different facts to tell apart —
 * and the operator acts differently on each one: start the service, upgrade
 * it, wait less, or give up on that run.
 *
 * A single "error" would leave that decision to a string comparison, and two
 * clients would compare it differently. Every negative here is named.
 *
 * ## Why there is no local fallback
 *
 * There is no case that says "and also try locally". A client that asked a
 * service and did not get an answer has to SAY so: a caller that quietly
 * answered from somewhere else would be reporting a fact about a source the
 * caller never named.
 */
sealed interface ServiceAnswer<out T> {

    /** The service answered. */
    data class Answered<out T>(val value: T) : ServiceAnswer<T>

    /** The service refused, and the refusal has a name. */
    data class Refused(val refusal: ServiceRefusal) : ServiceAnswer<Nothing>

    /** There is no service at the endpoint. */
    data class Unreachable(val endpoint: String, val detail: String) : ServiceAnswer<Nothing>

    /** What came back is not this protocol. */
    data class Unreadable(val detail: String) : ServiceAnswer<Nothing>

    /** The deadline went by before the answer arrived. */
    data object TimedOut : ServiceAnswer<Nothing>
}

/**
 * The version the service speaks.
 *
 * Two facts and no more: the schema of the wire and the version of the
 * product. The product's version is read from the product itself, so a
 * socket and a command line cannot disagree about which build they are.
 */
data class ServiceVersion(val schema: String, val productVersion: String)

/**
 * The description of the parameters a script declares, as an approved manifest declares them.
 *
 * ## What it carries
 *
 * - [description] is a JSON Schema 2020-12 document of the parameters: every value is a text,
 *   the parameters without a default are `required`, a boolean or a choice carries its `enum`,
 *   and a name the declaration does not carry is refused by `additionalProperties: false`. It
 *   is a REPRESENTATION of [contract] for a form, and not another contract.
 * - [contract] is the declaration itself, in the order it declares the parameters and in the
 *   shape a start sends it: the client that starts the run hands it back as the start's
 *   `parameterContract`, and the service checks the values against the same rules it judged
 *   the declaration with.
 * - [contractSha256] names [contract]: it is [ServiceCodec.parameterContractDigest] of it, and
 *   the client has already checked that it is.
 *
 * ## Where it comes from
 *
 * From the manifest an operator approved next to the script, and never from the script: the
 * service does not compile or run the script to describe it. A script without an approved
 * manifest, or one that changed after its manifest was approved, is answered with a refusal
 * instead of with one of these.
 */
data class ServiceParameterDescription(
    val schema: String,
    val description: JsonObject,
    val contract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec>,
    val contractSha256: String,
)

/**
 * The health of the service and of the substrate it was composed with.
 *
 * Not the health of the installation: that is `doctor`'s, and it talks about
 * the machine. This one talks about the service and about the material it
 * reads.
 */
data class ServiceHealth(
    val schema: String,
    val productVersion: String,
    val eventStore: String,
    val eventStorePresent: Boolean,
    val controlRoot: String,
    val controlRootPresent: Boolean,
)

/**
 * The identity of a run the service started.
 *
 * ## What the five facts are
 *
 * The [runId] is the run's own identity, and it is the one a client uses to
 * ask about the run afterwards. The [ownerId] is the authority that holds
 * the run's lease. The [correlationId] is the token the service chose and
 * passed to the run, so a reader of the run's own facts can join them to
 * this answer. The [startedAtMs] is when the run took its ownership. The
 * [configuration] is the configuration the service accepted, echoed back.
 *
 * ## Why this is the whole answer
 *
 * Because the service answers a start with the identity of the run and not
 * with the run's outcome: the run is still going when the answer is
 * written, and its outcome is another authority's answer — the one the
 * client's `runState` asks for.
 *
 * ## Why the configuration comes back
 *
 * Because the answer is the only place where a client can learn that the
 * configuration it sent is the configuration the run WILL HAVE. A service
 * that does not know the field ignores it in silence and starts the run
 * without it, and a client that cannot tell the two apart believes in a
 * configuration that is not there. The echo turns that silence into a
 * fact, and the client that receives it compares it with what it sent.
 *
 * ## When the runId cannot be asked about
 *
 * The [runId] is the run's identity, and whether the SAME credential may
 * ask about it is a question of the SCOPE the operator gave that credential,
 * and not of this answer. A credential that may start runs and read none
 * receives a [runId] it cannot ask about with that same credential: the
 * scope that governs reading is the operator's, and the service does not
 * widen it because a run was started. A client that has to follow the run
 * it starts needs a scope that reads runs as well.
 */
data class ServiceRunStart(
    val runId: String,
    val correlationId: String,
    val ownerId: String,
    val startedAtMs: Long,
    /**
     * The configuration the service accepted.
     *
     * EMPTY when the request carried no configuration. It is NEVER null:
     * an answer that does not carry the field is read as an answer that
     * carries no configuration, and the client compares that with what it
     * sent. A service that ignored the field is therefore a mismatch and
     * not a silent success.
     */
    val configuration: Map<String, String> = emptyMap(),
    /**
     * The parameter values the service accepted.
     *
     * EMPTY when the request carried no parameter values. It is NEVER null:
     * an answer that does not carry the field is read as an answer that
     * carries no values, and the client compares that with what it sent. A
     * service that ignored the field is therefore a mismatch and not a
     * silent success.
     *
     * They are the DELIVERED values, and not the effective ones: the
     * effective ones add the defaults of the script's own declaration, and
     * the service does not compile the script, so it does not know them.
     */
    val parameters: Map<String, String> = emptyMap(),
    /**
     * The tool provider the service accepted for this run, or null when the run asks none.
     *
     * It is NEVER a name the request did not carry: an answer that does not carry the field is
     * read as an answer that names no provider, and the client compares that with what it sent.
     * A service that ignored the field is therefore a mismatch and not a silent success: the
     * run would resolve its tools locally while the client believes a controller answered.
     */
    val toolProvider: String? = null,
) {

    /**
     * The answer WITHOUT the values of its configuration and of its parameters.
     *
     * The generated one would render them, and a line of log that carried
     * them would publish them to whoever reads the log. The values came from
     * the client and belong to the steps of the run, not to a diagnostic.
     */
    override fun toString(): String =
        "ServiceRunStart(runId=$runId, correlationId=$correlationId, ownerId=$ownerId, " +
            "startedAtMs=$startedAtMs, configuration=${configuration.size} entries, " +
            "parameters=${parameters.size} values)"
}

/**
 * The answer of a cancellation.
 *
 * ## What the three facts are
 *
 * The [runId] is the run that was closed. The [outcome] says whether THIS
 * call closed it (`cancelled`) or found it already closed
 * (`already-cancelled`). The [terminalAtMs] is when the run reached its
 * terminal, read from the durable facts and not from the moment the answer
 * was written.
 *
 * ## Why `already-cancelled` is an answer and not a refusal
 *
 * Because a cancellation repeated is not an error: the run is closed, once,
 * and the second call says so. A client that retries a cancel it already
 * sent —because the answer was lost— must not read the closed connection as
 * a failure of the cancellation.
 */
data class ServiceRunCancel(
    val runId: String,
    val outcome: String,
    val terminalAtMs: Long,
)

/**
 * A question of a run that is waiting for an answer.
 *
 * ## What the facts are
 *
 * The [opId] says WHICH question it is, and is what an answer names. The
 * [message] is the text the pipeline asked and [ok] the label of the button
 * that proceeds. [id] is the label the author gave the step, when it gave one.
 * [publishedAtMs] is when the run published the question and [expiresAtMs]
 * when it stops waiting for it, or `null` when the wait has no bound.
 *
 * ## What [declaredSubmitter] is NOT
 *
 * It is the attribution the pipeline author WROTE in the step. It says whom
 * the author expects to answer and it authorizes nobody: the service decides
 * who may answer from the credential of the request, never from this field.
 */
data class ServiceInputQuestion(
    val opId: String,
    val message: String,
    val ok: String,
    val id: String?,
    val declaredSubmitter: String?,
    val publishedAtMs: Long,
    val expiresAtMs: Long?,
)

/**
 * The answer of a request to answer a question.
 *
 * The [outcome] says whether THIS call recorded the answer (`answered`) or
 * found the very same answer already recorded by the same authorization
 * (`already-answered`). A client that retries an answer whose reply was lost
 * therefore reads a success and not a refusal; an answer that differs from
 * the one recorded is always a refusal, because a question has one answer.
 *
 * The [decision] is the one the service recorded.
 */
data class ServiceInputAnswer(
    val runId: String,
    val opId: String,
    val decision: ServiceInputDecision,
    val outcome: String,
)

/**
 * The lease of a provider session the service registered, of configuration or of credentials.
 *
 * The [sessionId] is what every later call about the session names, and the [leaseMillis] is how
 * long the service keeps the session without hearing from it: each poll renews the lease, and a
 * session that is not polled for longer than that lapses.
 */
data class ServiceProviderSession(
    val sessionId: String,
    val leaseMillis: Long,
)

/**
 * What a poll of a provider session found.
 *
 * Either nothing was asked while the service held the poll ([Idle]) or a run is waiting for the
 * values of some keys ([Asked]).
 */
sealed interface ServiceProviderPoll {

    /** No run asked for anything while the poll was held; the lease was renewed. */
    data object Idle : ServiceProviderPoll

    /**
     * A run is waiting for the values of [keys].
     *
     * The [requestId] is what the answer names. The keys are exactly the ones the run asked for,
     * and the answer carries those and no others.
     */
    data class Asked(val requestId: String, val keys: List<String>) : ServiceProviderPoll
}

/**
 * The acknowledgement of an answer or of a close of a provider session, of configuration or of
 * credentials.
 *
 * The [outcome] is `answered` when the service delivered the answer to the run that was waiting
 * for it, and `closed` when the session was closed.
 */
data class ServiceProviderAck(
    val sessionId: String,
    val outcome: String,
)

/**
 * The renewal of the budget of one tool acquisition that a poll asked for.
 *
 * The ask lives on: [budgetMillis] remain of the current slice before it expires, and
 * [totalBudgetMillis] remain until it can no longer be renewed. Both are relative to the
 * moment of the answer, so no clock has to agree with the service's. A renewal that finds
 * the budget spent is refused, never answered with a number that does not exist.
 */
data class ServiceAcquireRenewal(
    val sessionId: String,
    val budgetMillis: Long,
    val totalBudgetMillis: Long,
)

/**
 * What a poll of a credential provider session found.
 *
 * Either nothing was asked while the service held the poll ([Idle]) or a run is waiting for ONE
 * credential ([Asked]).
 */
sealed interface ServiceCredentialPoll {

    /** No run asked for anything while the poll was held; the lease was renewed. */
    data object Idle : ServiceCredentialPoll

    /**
     * A run is waiting for the credential [credentialId].
     *
     * The [requestId] is what the answer names and it can be answered ONCE. The [correlationId]
     * names the run that is waiting, so the controller can show its operator which execution the
     * credential is for, and the [kind] is the shape of the value the run expects.
     */
    data class Asked(
        val requestId: String,
        val correlationId: String,
        val credentialId: String,
        val kind: String,
    ) : ServiceCredentialPoll
}

/**
 * What a poll of a tool provider session found.
 *
 * Either nothing happened while the service held the poll ([Idle]), a run is waiting for a tool
 * release ([Acquire]) or a run released one it held ([Release]).
 */
sealed interface ServiceToolPoll {

    /** Nothing was asked or released while the poll was held; the lease was renewed. */
    data object Idle : ServiceToolPoll

    /**
     * A run is waiting for the tool [requirement].
     *
     * The [requestId] is what the answer names and it can be answered ONCE. The
     * [correlationId] names the run that is waiting, so the controller can show its operator
     * which execution the tool is for. The [attempt] is the ordinal of the acquisition within
     * that run —each execution of the scope, retries included, is a new acquisition with a new
     * ordinal— and [acquisitionOrdinal] is that same number under the name that says what it
     * counts: it is never the attempt of an execution.
     *
     * The [idempotencyKey] is the label the run repeats when it asks again after a lost answer:
     * the same key is the same ask, and it is never handed out twice.
     *
     * [budgetMillis] is the relative time the ask has left of its current slice and
     * [totalBudgetMillis] the relative time until it can no longer be renewed, as the service
     * communicated them in the poll that handed this ask over. Either is null when the service
     * communicated none, and neither is part of what this ask is: a copy does not carry them.
     */
    data class Acquire(
        val requestId: String,
        val correlationId: String,
        val attempt: Long,
        val idempotencyKey: String,
        val requirement: dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement,
    ) : ServiceToolPoll {

        /**
         * The ordinal of this acquisition within [correlationId], under its own name.
         *
         * The same number [attempt] has always carried, kept beside it so a reader does not
         * have to learn that the older word names an acquisition and not an execution.
         */
        val acquisitionOrdinal: Long get() = attempt

        /**
         * The relative time this ask has left of its current slice, or null when the service
         * communicated none.
         *
         * It is not a constructor property because consumers compiled against the poll without
         * a budget construct and copy this type with the five facts it always had; those
         * descriptors stay, and the budget arrives beside them.
         */
        var budgetMillis: Long? = null
            internal set

        /** The relative time until this ask can no longer be renewed, or null as [budgetMillis]. */
        var totalBudgetMillis: Long? = null
            internal set

        /**
         * An acquisition with the budget a poll communicated.
         *
         * The five facts of identity are the ones of the primary constructor; the budget is
         * communication about them, not another fact of identity.
         */
        constructor(
            requestId: String,
            correlationId: String,
            attempt: Long,
            idempotencyKey: String,
            requirement: dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement,
            budgetMillis: Long?,
            totalBudgetMillis: Long?,
        ) : this(requestId, correlationId, attempt, idempotencyKey, requirement) {
            this.budgetMillis = budgetMillis
            this.totalBudgetMillis = totalBudgetMillis
        }
    }

    /**
     * A run released the acquisition [idempotencyKey] of the tool [name] version [version].
     *
     * The scope that held it is over. A release is a notice and not a question: it is delivered
     * once, to the session the acquisition was asked of.
     */
    data class Release(
        val idempotencyKey: String,
        val correlationId: String,
        val name: String,
        val version: String,
    ) : ServiceToolPoll
}

/**
 * Where one key of a run's configuration came from.
 *
 * The [origin] is `request` when the start request set the key itself and `provider` when the
 * provider supplied it; the [type] is the type the value was validated as.
 */
data class ServiceConfigurationEntry(
    val name: String,
    val origin: String,
    val type: String,
)

/**
 * The provenance of the configuration a run was started with. It never carries a value.
 *
 * ## What the facts are
 *
 * The [entries] say where each key came from and which type it has. The [precedence] lists the
 * origins from the strongest to the weakest, so a reader sees which one wins when two set the
 * same key: a key the request set itself is never asked of the provider. The [provider] and its
 * [revision] are present only when a provider took part, and so is the [sourceDigest] of what the
 * provider answered. The [digest] is the hash of the snapshot the run was given, which is the
 * snapshot the run keeps.
 */
data class ServiceRunConfiguration(
    val runId: String,
    val digest: String,
    val precedence: List<String>,
    val entries: List<ServiceConfigurationEntry>,
    val provider: String? = null,
    val revision: String? = null,
    val sourceDigest: String? = null,
)

/**
 * One item of a street.
 *
 * A record, the end of the street, or a refusal: three facts, and a client
 * that could not tell them apart would keep reading a street that had already
 * been refused.
 */
sealed interface ServiceStreetItem {

    /** A record of the street. */
    data class Record(
        val cursor: String,
        val document: JsonObject,
        val hasMore: Boolean,
    ) : ServiceStreetItem

    /** The street ended. */
    data class End(val reason: ServiceEndReason, val cursor: String) : ServiceStreetItem

    /** The service refused the street. */
    data class Refused(val refusal: ServiceRefusal) : ServiceStreetItem
}

/**
 * A street of the service: the records that follow, one at a time.
 *
 * The street owns the connection it reads on, and closing it closes that
 * connection. It is the client's way of saying "I am done" — and a client
 * that stops reading without closing leaves the service's thread waiting for
 * a line that will never come.
 */
interface ServiceStreet : AutoCloseable {

    /**
     * The next item of the street, or `null` when the street is over.
     *
     * `null` means the connection ended without an end line: the street was
     * cut. The end of a street that ENDED is an item
     * ([ServiceStreetItem.End]), and the two are different facts.
     */
    fun next(): ServiceStreetItem?
}

/**
 * A line-oriented connection to the service.
 *
 * The seam the client is written against: a connection that writes a line
 * and reads a line. It is INTERNAL on purpose — the client is the public
 * surface, and a public seam for "a socket" would be a promise about the
 * transport that the contract does not need.
 */
internal interface ServiceChannel : AutoCloseable {

    /** Writes [line] as one line of the wire. */
    fun write(line: String)

    /** The next line, or what stopped it from arriving. */
    fun readLine(): ServiceRead
}

/** What the reading of a line produced. */
internal sealed interface ServiceRead {

    /** The line arrived. */
    data class Line(val text: String) : ServiceRead

    /** The peer closed the connection. */
    data object Closed : ServiceRead

    /** The deadline went by before the line arrived. */
    data object TimedOut : ServiceRead
}

/**
 * Opens connections to the service.
 *
 * The seam's factory: it exists so that a test can hand the client a
 * connection it controls, and so that the transport is chosen in ONE place.
 */
internal fun interface ServiceChannelFactory {

    /**
     * Opens a connection to [endpoint].
     *
     * Throws [IOException] when there is no service there: the client turns
     * that into a NAMED negative instead of a stack trace.
     */
    fun open(endpoint: Path, deadlineMillis: Long?): ServiceChannel
}

/**
 * The typed client of the local service.
 *
 * ## What it owns
 *
 * The conversation: it writes the request, reads the answer, and hands back
 * a typed value or a NAMED negative. It knows the wire and nothing else — no
 * store, no run, no presentation.
 *
 * ## What it does NOT own
 *
 * The command line's parser, its formats and its exit codes. The client
 * answers questions about runs; it does not know what a verb is, and a
 * consumer that wants the command line's presentation renders the value this
 * client returns with its own renderer.
 *
 * ## Why the client is a value and not a script
 *
 * Every question is a method that returns a [ServiceAnswer]. A client that
 * connected and then wrote its own protocol by hand would be a second codec,
 * and the copy is the one that drifts.
 *
 * ## The deadline
 *
 * The deadline is the CLIENT's, and it is explicit: a client that names none
 * waits, because a street that is alive has no end to guess. A deadline that
 * goes by closes the connection and the service's thread for that connection
 * learns of it through the broken write. Nothing about the RUN is touched:
 * the service is read-only and the client has no line to the substrate.
 */
class ServiceClient internal constructor(
    /** The socket of the service. */
    private val endpoint: Path,
    /** The authorization this client presents; the service refuses a question without one. */
    private val credential: String,
    /** How long the client waits for an answer; `null` waits as long as it takes. */
    private val deadline: Duration?,
    /** The schema this client speaks. */
    internal val schema: String,
    /** The seam the connection comes from. */
    private val channels: ServiceChannelFactory,
) {

    /**
     * A client of the service at [endpoint], presenting [credential].
     *
     * The public shape of the client: a socket, the authorization that opens
     * it, and a deadline the caller names. A client that names no deadline
     * waits, because a live service has no end to guess.
     *
     * ## Why the authorization is REQUIRED
     *
     * Because the service asks every question for one: a client that could
     * be built without it would connect, write a line and be refused with
     * `not-authorized`, and a client that cannot work should not compile.
     * The token is a secret the operator issued —it is not a pipeline
     * credential— and a client that presents the wrong one is answered with
     * a named refusal, never with a silent answer from somewhere else.
     */
    constructor(
        endpoint: Path,
        credential: String,
        deadline: Duration? = null,
        schema: String = ServiceProtocol.SCHEMA,
    ) : this(endpoint, credential, deadline, schema, UnixServiceChannels)

    /**
     * The version of the service and of the protocol.
     */
    fun version(): ServiceAnswer<ServiceVersion> =
        ask(ServiceRequest.Version(schema)).narrow { result ->
            val version = result.string("productVersion") ?: return@narrow ServiceAnswer.Unreadable("no productVersion")
            ServiceAnswer.Answered(ServiceVersion(result.string("schema") ?: schema, version))
        }

    /**
     * The health of the service.
     */
    fun health(): ServiceAnswer<ServiceHealth> =
        ask(ServiceRequest.Health(schema)).narrow { result ->
            val eventStore = result.string("eventStore") ?: return@narrow ServiceAnswer.Unreadable("no eventStore")
            val controlRoot = result.string("controlRoot") ?: return@narrow ServiceAnswer.Unreadable("no controlRoot")
            ServiceAnswer.Answered(
                ServiceHealth(
                    schema = result.string("schema") ?: schema,
                    productVersion = result.string("productVersion") ?: "unknown",
                    eventStore = eventStore,
                    eventStorePresent = result.boolean("eventStorePresent") ?: false,
                    controlRoot = controlRoot,
                    controlRootPresent = result.boolean("controlRootPresent") ?: false,
                ),
            )
        }

    /**
     * The state of [runId], as the SAME observation the command line renders.
     *
     * The value is a
     * [dev.rubentxu.pipeline.v2.runtime.inspect.RuntimeObservation], the
     * published type: a client that received a copy of it would be able to
     * disagree with the command line about what a run looks like.
     */
    fun runState(runId: String): ServiceAnswer<RuntimeObservation> =
        ask(ServiceRequest.RunState(schema, runId)).narrow { result ->
            when (val decoded = ServiceRunState.decode(result)) {
                is ServiceRunStateDecoding.Observed -> ServiceAnswer.Answered(decoded.observation)
                is ServiceRunStateDecoding.Unreadable -> ServiceAnswer.Unreadable(decoded.reason)
            }
        }

    /**
     * Starts a run and returns its identity.
     *
     * ## What the client names and what it does not
     *
     * The client names the [script] and, optionally, the [workspace] — by
     * their names inside the directories the operator admitted, never by a
     * path. Everything else is the service's decision: the argv, the
     * deadline, the policy.
     *
     * ## The configuration
     *
     * The [configuration] is the set of name/value pairs the steps of the
     * run will see in their environment. It is a snapshot, and it is NOT a
     * secret: the values end up in the environment of the steps, which
     * every process of the step inherits, and the service cannot tell a
     * secret from a plain text.
     *
     * ## What the client does with the answer
     *
     * It COMPARES the configuration the answer carries with the one it
     * sent, and a difference is an [ServiceAnswer.Unreadable] — never a
     * successful start that quietly runs with another configuration. The
     * comparison happens on EVERY path, including the idempotent one: the
     * answer of a repeated request carries the configuration of the request
     * that is being answered, and a request that repeats a key with
     * another configuration is refused by the service before this point.
     *
     * The detail of that refusal names the run, because the run EXISTS: a
     * service that ignored the configuration started it without one, and
     * the operator is the one who has to cancel it.
     *
     * ## The idempotency key
     *
     * A request that carries an [idempotencyKey] and repeats with the same
     * payload is the SAME request: the service answers with the same
     * `runId` and does not start a second run. A request that repeats the
     * key with a different payload is refused with `idempotency-conflict`.
     * A request with no key is a request that does not ask to be
     * repeatable.
     *
     * ## The stash imports
     *
     * The [stashes] are the NAMES of stash import directories inside the directory the
     * operator admitted for workspaces. The run verifies and places each one before it owns
     * itself, so an answered start is a start whose `unstash` finds them. The answer echoes the
     * names, and a difference is an [ServiceAnswer.Unreadable]: a service that does not know
     * the field started the run without them.
     *
     * ## The tool provider
     *
     * The [toolProvider] is the NAME of a tool provider session this client registered. When it
     * is present, the run resolves every tool it asks for through that session and never from
     * the local installations: the answer echoes the name, and a difference is an
     * [ServiceAnswer.Unreadable] for the same reason the stash imports are. When it is absent,
     * the run resolves its tools from what is installed on the machine, which is the start that
     * always was.
     *
     * ## The sensitive parameters
     *
     * This overload declares no name sensitive, which is the start that
     * always was. Declaring names is the additive overload below, whose
     * [sensitiveParameters] has no default so no call can be ambiguous
     * between the two: a compiled consumer keeps linking against this
     * signature, and a caller that protects a value names the declaration
     * explicitly.
     *
     * ## The deadline
     *
     * This call waits for the run to OWN ITSELF, which is not the same as
     * waiting for it to finish: the answer comes when the run has its
     * lease, and the run keeps going after it. A client that gives this
     * call a short deadline will hear `timed-out` while the run starts
     * anyway, so the deadline here is the client's decision to make.
     */
    // Every parameter is one named, defaulted field of `run.start`; a request object would be
    // a second way to say the same start.
    @Suppress("LongParameterList")
    fun startRun(
        script: String,
        workspace: String? = null,
        idempotencyKey: String? = null,
        configuration: Map<String, String> = emptyMap(),
        parameters: Map<String, String> = emptyMap(),
        parameterContract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec> = emptyList(),
        configurationProvider: ServiceProviderReference? = null,
        credentialProvider: String? = null,
        stashes: List<String> = emptyList(),
        toolProvider: String? = null,
    ): ServiceAnswer<ServiceRunStart> =
        startRunWithSensitive(
            script,
            workspace,
            idempotencyKey,
            configuration,
            parameters,
            parameterContract,
            configurationProvider,
            credentialProvider,
            stashes,
            toolProvider,
            emptyList(),
        )

    /**
     * Starts a run whose [parameters] include values that must not rest on a disk.
     *
     * [sensitiveParameters] is a list of NAMES —references, never values— the
     * service excludes from the snapshot it writes for the child. The overload
     * is additive: the signature without it is unchanged, so a consumer
     * compiled against it keeps linking, and this one is chosen only by a
     * caller that passes the declaration.
     *
     * ## The support is negotiated before anything sensitive is sent
     *
     * A service that knows the field declares `supportsSensitiveParameters`
     * in its version answer; one that does not know it is asked first and
     * the start is never sent —its answer, or a refusal to answer, is the
     * result— because a service that ignores the field would persist the
     * literal values in clear. An empty declaration sends no question: it
     * is the start that always was, and it behaves exactly like the
     * overload without the parameter.
     *
     * ## What the answer must carry
     *
     * The names, echoed, and the values of every parameter that is NOT
     * declared sensitive —and never the sensitive ones: the acknowledgement
     * of a start reflects no secret. A difference in either is
     * [ServiceAnswer.Unreadable] naming the run, the same fact the stash
     * and tool echoes already give the caller: the run exists, and the
     * operator is the one who has to cancel it.
     *
     * ## What a removed value means
     *
     * A name declared sensitive is ABSENT from the snapshot, never masked:
     * the run reads the default its script declares, or the parameter is
     * absent, or the child refuses the run by name when no other channel
     * serves the value. Removing the name from the snapshot does not
     * silently deliver a placeholder as the value.
     */
    @Suppress("LongParameterList")
    fun startRun(
        script: String,
        workspace: String? = null,
        idempotencyKey: String? = null,
        configuration: Map<String, String> = emptyMap(),
        parameters: Map<String, String> = emptyMap(),
        parameterContract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec> = emptyList(),
        configurationProvider: ServiceProviderReference? = null,
        credentialProvider: String? = null,
        stashes: List<String> = emptyList(),
        toolProvider: String? = null,
        sensitiveParameters: List<String>,
    ): ServiceAnswer<ServiceRunStart> =
        startRunWithSensitive(
            script,
            workspace,
            idempotencyKey,
            configuration,
            parameters,
            parameterContract,
            configurationProvider,
            credentialProvider,
            stashes,
            toolProvider,
            sensitiveParameters,
        )

    @Suppress("LongParameterList")
    private fun startRunWithSensitive(
        script: String,
        workspace: String?,
        idempotencyKey: String?,
        configuration: Map<String, String>,
        parameters: Map<String, String>,
        parameterContract: List<dev.rubentxu.pipeline.v2.domain.ParameterSpec>,
        configurationProvider: ServiceProviderReference?,
        credentialProvider: String?,
        stashes: List<String>,
        toolProvider: String?,
        sensitiveParameters: List<String>,
    ): ServiceAnswer<ServiceRunStart> {
        if (sensitiveParameters.isNotEmpty()) {
            val supported = ask(ServiceRequest.Version(schema)).narrow { result ->
                if (result.boolean("supportsSensitiveParameters") == true) {
                    ServiceAnswer.Answered(Unit)
                } else {
                    ServiceAnswer.Unreadable(
                        "the service does not declare support for sensitive parameters, " +
                            "and the start that carries their values was not sent",
                    )
                }
            }
            when (supported) {
                is ServiceAnswer.Answered -> Unit
                is ServiceAnswer.Refused -> return supported
                is ServiceAnswer.Unreachable -> return supported
                is ServiceAnswer.Unreadable -> return supported
                else -> return ServiceAnswer.TimedOut
            }
        }
        return ask(
            ServiceRequest.StartRun(
                schema = schema,
                script = script,
                workspace = workspace,
                idempotencyKey = idempotencyKey,
                configuration = configuration,
                parameters = parameters,
                parameterContract = parameterContract,
                configurationProvider = configurationProvider,
                credentialProvider = credentialProvider,
                stashes = stashes,
                toolProvider = toolProvider,
            ).withSensitiveParameters(sensitiveParameters),
        ).narrow { result ->
            val runId = result.string("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val correlationId = result.string("correlationId")
                ?: return@narrow ServiceAnswer.Unreadable("no correlationId")
            val ownerId = result.string("ownerId")
                ?: return@narrow ServiceAnswer.Unreadable("no ownerId")
            val startedAtMs = result.long("startedAtMs")
                ?: return@narrow ServiceAnswer.Unreadable("no startedAtMs")
            val echoed = result.configuration()
            if (echoed != configuration) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries a configuration that is not the one that was sent " +
                        "(run $runId)",
                )
            }
            if (result.sensitiveParameters() != sensitiveParameters) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries sensitive parameter names that are not the ones that were sent " +
                        "(run $runId)",
                )
            }
            val echoedParameters = result.parameters()
            val expectedParameters = parameters.filterKeys { it !in sensitiveParameters.toSet() }
            if (echoedParameters != expectedParameters) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries parameter values that are not the ones that were sent " +
                        "(run $runId)",
                )
            }
            if (result.stashImports() != stashes) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries stash imports that are not the ones that were sent (run $runId)",
                )
            }
            val echoedToolProvider = result.text("toolProvider")
            if (echoedToolProvider != toolProvider) {
                return@narrow ServiceAnswer.Unreadable(
                    "the answer carries a tool provider that is not the one that was sent (run $runId)",
                )
            }
            ServiceAnswer.Answered(
                ServiceRunStart(runId, correlationId, ownerId, startedAtMs, echoed, echoedParameters, echoedToolProvider),
            )
        }
    }

    /**
     * Asks the service to DESCRIBE the parameters of [script].
     *
     * ## Where the description comes from
     *
     * From the manifest an operator approved for the script —`<script>.parameters.json`, next
     * to it under the service's root of scripts, written by `pipelinek validate
     * --parameter-manifest`— and never from the script itself: describing a script by
     * compiling it would run the author's code inside the service. The service checks that
     * the manifest still describes the script it names, that its contract is the one its
     * digest names, and that the declaration is one a start would accept.
     *
     * ## What the answer is
     *
     * The description, the contract and its digest (see [ServiceParameterDescription]), or a
     * refusal: `script-not-admitted` for a script the service would not start, and
     * `describe-parameters-refused` with the reason when the script has no approved manifest,
     * when the manifest cannot be read or its contract does not match its digest, when the
     * script changed after the manifest was approved, or when the declaration is not one a
     * start accepts.
     *
     * An answer whose contract is not the one its digest names is `Unreadable`, and not a
     * description: a client that started a run under it would start it under a contract
     * nobody approved.
     */
    fun describeParameters(script: String): ServiceAnswer<ServiceParameterDescription> =
        ask(ServiceRequest.DescribeParameters(schema, script)).narrow { result ->
            val description = result["description"] as? JsonObject
                ?: return@narrow ServiceAnswer.Unreadable("no description")
            val contract = result["contract"]?.let { ParameterContractCodec.decodeParameterContract(it) }
                ?: return@narrow ServiceAnswer.Unreadable("no contract")
            val contractSha256 = (result["contractSha256"] as? JsonPrimitive)?.contentOrNull
                ?: return@narrow ServiceAnswer.Unreadable("no contract digest")
            if (contractSha256 != ServiceCodec.parameterContractDigest(contract)) {
                return@narrow ServiceAnswer.Unreadable(
                    "the contract the answer carries is not the one its digest names",
                )
            }
            ServiceAnswer.Answered(ServiceParameterDescription(schema, description, contract, contractSha256))
        }

    /**
     * Registers a configuration provider session named [provider] that can supply [keys].
     *
     * ## What a session is
     *
     * A lease the service holds for as long as the client keeps polling it. The service never
     * opens a connection to the client: the client asks [pollProvider] and the service answers
     * with the keys a run is waiting for. A session is registered under the credential of this
     * client, and only a run started with the SAME credential can ask it for values.
     *
     * ## What is refused
     *
     * A name that is not legal, a key labelled as a secret —the channel carries configuration
     * and a secret is not configuration—, a type the service does not know, a repeated key and a
     * name that a live session of the same credential already holds.
     */
    fun registerProvider(
        provider: String,
        keys: List<ServiceProviderKey>,
    ): ServiceAnswer<ServiceProviderSession> =
        ask(ServiceRequest.ProviderRegister(schema, provider, keys)).narrow { result ->
            val sessionId = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val leaseMillis = result.number("leaseMillis")
                ?: return@narrow ServiceAnswer.Unreadable("no leaseMillis")
            ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
        }

    /**
     * Asks the session [sessionId] whether a run is waiting for values, holding the call for at
     * most [waitMillis].
     *
     * The service caps the wait with its own limit, and the call renews the lease of the session.
     * The deadline this client was built with has to be longer than the wait, or the call reports
     * `timed-out` while the service still holds the poll.
     */
    fun pollProvider(sessionId: String, waitMillis: Long): ServiceAnswer<ServiceProviderPoll> =
        ask(ServiceRequest.ProviderPoll(schema, sessionId, waitMillis)).narrow { result ->
            when (result.text("state")) {
                "idle" -> ServiceAnswer.Answered(ServiceProviderPoll.Idle)
                "asked" -> {
                    val requestId = result.text("requestId")
                        ?: return@narrow ServiceAnswer.Unreadable("no requestId")
                    val names = result["keys"] as? JsonArray
                        ?: return@narrow ServiceAnswer.Unreadable("no keys")
                    val keys = names.map { name ->
                        (name as? JsonPrimitive)?.contentOrNull
                            ?: return@narrow ServiceAnswer.Unreadable("a key that cannot be read")
                    }
                    ServiceAnswer.Answered(ServiceProviderPoll.Asked(requestId, keys))
                }
                else -> ServiceAnswer.Unreadable("no state")
            }
        }

    /**
     * Answers what the poll asked: the [values] of exactly the asked keys, read from the source at
     * [revision].
     *
     * The values are text and are checked against the type each key was registered with. They
     * never travel in a log line: the request renders no values.
     */
    fun answerProvider(
        sessionId: String,
        requestId: String,
        revision: String,
        values: Map<String, String>,
    ): ServiceAnswer<ServiceProviderAck> =
        ask(ServiceRequest.ProviderAnswer(schema, sessionId, requestId, revision, values)).narrow { result ->
            val answeredSession = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val outcome = result.text("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceProviderAck(answeredSession, outcome))
        }

    /**
     * Closes the session [sessionId] instead of letting its lease lapse.
     *
     * A run that is waiting for the session is refused at once, with the reason that the provider
     * is gone.
     */
    fun closeProvider(sessionId: String): ServiceAnswer<ServiceProviderAck> =
        ask(ServiceRequest.ProviderClose(schema, sessionId)).narrow { result ->
            val closedSession = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val outcome = result.text("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceProviderAck(closedSession, outcome))
        }

    /**
     * Registers a credential provider session named [provider].
     *
     * ## What a session is
     *
     * A lease the service holds for as long as the client keeps polling it, like the session of
     * [registerProvider]. The credentials stay with the client: a run that is started with
     * `credentialProvider = provider` asks the session for ONE credential at the moment it needs
     * it, and the client answers or denies. The service never stores a credential it was not
     * asked to hand out.
     *
     * ## Who can ask it
     *
     * Only a run started with the SAME credential as this client. A session is registered under
     * the credential of this client, so a client that presents another one can neither register
     * a name this one holds nor answer what this one was asked.
     *
     * ## What is refused
     *
     * A name that is not legal, a name a live session of the same credential already holds, a
     * service that was not started to serve credential sessions, and a credential that is not
     * allowed to start runs.
     */
    fun registerCredentialProvider(provider: String): ServiceAnswer<ServiceProviderSession> =
        ask(ServiceRequest.CredentialRegister(schema, provider)).narrow { result ->
            val sessionId = result.text("sessionId")
                ?: return@narrow ServiceAnswer.Unreadable("no sessionId")
            val leaseMillis = result.number("leaseMillis")
                ?: return@narrow ServiceAnswer.Unreadable("no leaseMillis")
            ServiceAnswer.Answered(ServiceProviderSession(sessionId, leaseMillis))
        }

    /**
     * Asks the credential session [sessionId] whether a run is waiting for a credential, holding
     * the call for at most [waitMillis].
     *
     * The service caps the wait with its own limit, and the call renews the lease of the session.
     * A client that polls less often than the lease lets the session lapse, and a run that was
     * waiting for it is denied: there is no fallback to another source.
     */
    fun pollCredentialProvider(sessionId: String, waitMillis: Long): ServiceAnswer<ServiceCredentialPoll> =
        ask(ServiceRequest.CredentialPoll(schema, sessionId, waitMillis)).narrow { result ->
            when (result.text("state")) {
                "idle" -> ServiceAnswer.Answered(ServiceCredentialPoll.Idle)
                "asked" -> ServiceAnswer.Answered(
                    ServiceCredentialPoll.Asked(
                        requestId = result.text("requestId")
                            ?: return@narrow ServiceAnswer.Unreadable("no requestId"),
                        correlationId = result.text("correlationId")
                            ?: return@narrow ServiceAnswer.Unreadable("no correlationId"),
                        credentialId = result.text("credentialId")
                            ?: return@narrow ServiceAnswer.Unreadable("no credentialId"),
                        kind = result.text("kind")
                            ?: return@narrow ServiceAnswer.Unreadable("no kind"),
                    ),
                )
                else -> ServiceAnswer.Unreadable("no state")
            }
        }

    /**
     * Hands the credential [value] over for the request [requestId], and nothing else.
     *
     * ## What travels
     *
     * The bytes as Base64 text inside the request line, up to
     * [ServiceProtocol.MAX_CREDENTIAL_VALUE_BYTES]. The caller owns [value] and should clear it
     * once this returns; the text this call builds for the line is a JVM string, which nothing
     * can wipe, so the boundary that protects it is the private socket and not the client.
     *
     * ## What it is
     *
     * A request is answered ONCE. A second answer to the same [requestId], an answer from
     * another credential and an answer after the request expired are refused.
     */
    fun grantCredential(sessionId: String, requestId: String, value: ByteArray): ServiceAnswer<ServiceProviderAck> =
        answerCredential(
            ServiceRequest.CredentialAnswer(
                schema = schema,
                sessionId = sessionId,
                requestId = requestId,
                granted = true,
                value = java.util.Base64.getEncoder().encodeToString(value),
            ),
        )

    /**
     * Refuses to hand out the credential asked by the request [requestId].
     *
     * The run that was waiting is denied at once and does not fall back to another source.
     */
    fun denyCredential(sessionId: String, requestId: String): ServiceAnswer<ServiceProviderAck> =
        answerCredential(
            ServiceRequest.CredentialAnswer(
                schema = schema,
                sessionId = sessionId,
                requestId = requestId,
                granted = false,
                value = null,
            ),
        )

    /**
     * Closes the credential session [sessionId] instead of letting its lease lapse.
     *
     * A run that is waiting for the session is denied at once, with the reason that the provider
     * is gone.
     */
    fun closeCredentialProvider(sessionId: String): ServiceAnswer<ServiceProviderAck> =
        ask(ServiceRequest.CredentialClose(schema, sessionId)).narrow { result -> acknowledgement(result) }

    private fun answerCredential(request: ServiceRequest.CredentialAnswer): ServiceAnswer<ServiceProviderAck> =
        ask(request).narrow { result -> acknowledgement(result) }

    internal fun acknowledgement(result: JsonObject): ServiceAnswer<ServiceProviderAck> {
        val session = result.text("sessionId") ?: return ServiceAnswer.Unreadable("no sessionId")
        val outcome = result.text("outcome") ?: return ServiceAnswer.Unreadable("no outcome")
        return ServiceAnswer.Answered(ServiceProviderAck(session, outcome))
    }

    /**
     * Where the configuration of the run [runId] came from: the origin and the type of each key,
     * the provider and its revision, and the digests of the snapshot. It never carries a value.
     */
    fun runConfiguration(runId: String): ServiceAnswer<ServiceRunConfiguration> =
        ask(ServiceRequest.RunConfigurationQuery(schema, runId)).narrow { result ->
            val answeredRun = result.text("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val digest = result.text("digest")
                ?: return@narrow ServiceAnswer.Unreadable("no digest")
            val precedence = (result["precedence"] as? JsonArray)?.map { origin ->
                (origin as? JsonPrimitive)?.contentOrNull
                    ?: return@narrow ServiceAnswer.Unreadable("an origin that cannot be read")
            } ?: return@narrow ServiceAnswer.Unreadable("no precedence")
            val entries = (result["entries"] as? JsonArray)?.map { entry ->
                val item = entry as? JsonObject
                    ?: return@narrow ServiceAnswer.Unreadable("an entry that cannot be read")
                ServiceConfigurationEntry(
                    name = item.text("name")
                        ?: return@narrow ServiceAnswer.Unreadable("an entry with no name"),
                    origin = item.text("origin")
                        ?: return@narrow ServiceAnswer.Unreadable("an entry with no origin"),
                    type = item.text("type")
                        ?: return@narrow ServiceAnswer.Unreadable("an entry with no type"),
                )
            } ?: return@narrow ServiceAnswer.Unreadable("no entries")
            ServiceAnswer.Answered(
                ServiceRunConfiguration(
                    runId = answeredRun,
                    digest = digest,
                    precedence = precedence,
                    entries = entries,
                    provider = result.text("provider"),
                    revision = result.text("revision"),
                    sourceDigest = result.text("sourceDigest"),
                ),
            )
        }

    /**
     * Cancels the run [runId] and returns its terminal.
     *
     * ## What the call does
     *
     * It asks the service to close the run: the service ends the process
     * that runs it —if it is one of the runs the service supervises— and
     * the run's own durable facts record the terminal. The answer is the
     * terminal, read from those facts.
     *
     * ## The idempotency of a repeated call
     *
     * Cancelling twice is not an error: the second call answers
     * `already-cancelled` with the SAME terminal. A client that retries a
     * cancel whose answer was lost reads a closed run, not a failure.
     *
     * ## The reason
     *
     * The [reason] is the operator's own words for why, and they are
     * recorded verbatim in the run's history. It is optional: a
     * cancellation without one carries the product's own word for it.
     */
    fun cancelRun(
        runId: String,
        reason: String? = null,
    ): ServiceAnswer<ServiceRunCancel> =
        ask(ServiceRequest.CancelRun(schema, runId, reason)).narrow { result ->
            val answered = result.string("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val outcome = result.string("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            val terminalAtMs = result.long("terminalAtMs")
                ?: return@narrow ServiceAnswer.Unreadable("no terminalAtMs")
            ServiceAnswer.Answered(ServiceRunCancel(answered, outcome, terminalAtMs))
        }

    /**
     * The questions of [runId] that are waiting for an answer.
     *
     * ## What the call returns
     *
     * The questions the run published and nobody has answered yet, that have
     * not expired and whose run has not reached its terminal. The list is
     * empty when the run asks nothing at the moment; it is never a guess.
     *
     * ## What the call needs
     *
     * An authorization that may answer the questions of the run. Reading them
     * is the right of whoever may answer, because the text of a question can
     * hold what only that person should read.
     */
    fun pendingInputs(runId: String): ServiceAnswer<List<ServiceInputQuestion>> =
        ask(ServiceRequest.ListInputs(schema, runId)).narrow { result ->
            val items = result["inputs"] as? JsonArray
                ?: return@narrow ServiceAnswer.Unreadable("no inputs")
            val questions = items.map { item ->
                (item as? JsonObject)?.question()
                    ?: return@narrow ServiceAnswer.Unreadable("a question that cannot be read")
            }
            ServiceAnswer.Answered(questions)
        }

    /**
     * Answers the question [opId] of the run [runId] with [decision].
     *
     * ## Who answers
     *
     * The authorization the client was built with. The call carries no name of
     * the responder: the service attributes the answer to the credential, and
     * a name written here would be a claim and not a fact.
     *
     * ## One answer per question
     *
     * A question has ONE answer. If two clients answer it at the same time,
     * one is recorded and the other is refused as already answered, so the run
     * never continues twice. Repeating the SAME answer with the SAME
     * authorization is not a refusal: it answers `already-answered`.
     *
     * The [message] is the responder's own words, recorded in the run's
     * history. It is optional.
     */
    fun answerInput(
        runId: String,
        opId: String,
        decision: ServiceInputDecision,
        message: String? = null,
    ): ServiceAnswer<ServiceInputAnswer> =
        ask(ServiceRequest.AnswerInput(schema, runId, opId, decision, message)).narrow { result ->
            val answeredRun = result.text("runId")
                ?: return@narrow ServiceAnswer.Unreadable("no runId")
            val answeredOp = result.text("opId")
                ?: return@narrow ServiceAnswer.Unreadable("no opId")
            val recorded = result.text("decision")?.let(ServiceInputDecision::ofWord)
                ?: return@narrow ServiceAnswer.Unreadable("no decision")
            val outcome = result.text("outcome")
                ?: return@narrow ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceInputAnswer(answeredRun, answeredOp, recorded, outcome))
        }

    /**
     * The events of [runId], from [after] onwards.
     *
     * A `null` [after] asks for the whole history of the run. The street is
     * the client's to close: closing it closes the connection.
     */
    fun events(runId: String, after: EventCursor? = null): ServiceAnswer<ServiceStreet> =
        street(ServiceSubscriptionRequest.EventsFollow(schema, runId, after))

    /**
     * The console of [runId], from the frame ordinal [after] onwards.
     *
     * `-1` is the position before the first frame of the run.
     */
    fun output(runId: String, after: Long = -1L): ServiceAnswer<ServiceStreet> =
        street(ServiceSubscriptionRequest.OutputFollow(schema, runId, after))

    /**
     * The answer of [request], on a connection of its own.
     *
     * One request per connection is the wire's rule, so every question opens
     * its own connection and closes it when it is answered.
     */
    internal fun ask(request: ServiceRequest): ServiceAnswer<JsonObject> {
        val channel = open() ?: return ServiceAnswer.Unreachable(endpoint.toString(), "no service at the endpoint")
        return try {
            channel.write(ServiceCodec.encode(request, credential))
            when (val read = channel.readLine()) {
                is ServiceRead.Line -> when (val decoded = ServiceCodec.decodeLine(read.text)) {
                    is ServiceLine.Answered -> if (decoded.schema == schema) {
                        ServiceAnswer.Answered(decoded.result)
                    } else {
                        // The answer is of ANOTHER protocol. Reading it as an
                        // answer would be reporting a success that this
                        // contract never promised.
                        ServiceAnswer.Unreadable("the answer speaks schema '${decoded.schema}'")
                    }
                    is ServiceLine.Refused -> ServiceAnswer.Refused(decoded.refusal)
                    else -> ServiceAnswer.Unreadable("the line is not an answer of this protocol")
                }
                ServiceRead.Closed -> ServiceAnswer.Unreachable(
                    endpoint.toString(),
                    "the service closed the connection without answering",
                )
                ServiceRead.TimedOut -> ServiceAnswer.TimedOut
            }
        } catch (failure: IOException) {
            ServiceAnswer.Unreachable(endpoint.toString(), failure.message ?: failure.javaClass.simpleName)
        } finally {
            channel.close()
        }
    }

    /**
     * The street of [request], on a connection of its own.
     */
    private fun street(request: ServiceSubscriptionRequest): ServiceAnswer<ServiceStreet> {
        val channel = open() ?: return ServiceAnswer.Unreachable(endpoint.toString(), "no service at the endpoint")
        return try {
            channel.write(ServiceCodec.encode(request, credential))
            ServiceAnswer.Answered(SocketServiceStreet(channel))
        } catch (failure: IOException) {
            channel.close()
            ServiceAnswer.Unreachable(endpoint.toString(), failure.message ?: failure.javaClass.simpleName)
        }
    }

    /**
     * A connection to the endpoint, or null when there is none.
     */
    private fun open(): ServiceChannel? = try {
        channels.open(endpoint, deadlineMillis())
    } catch (_: IOException) {
        null
    }

    /** The deadline in milliseconds, or null when there is none. */
    private fun deadlineMillis(): Long? = deadline?.toMillis()

    /**
     * The answer narrowed to the value the caller asked for.
     *
     * The negatives are carried over UNCHANGED: a refusal stays a refusal and
     * an unreachable service stays unreachable, whatever the caller was
     * going to do with the value.
     */
    internal fun <T> ServiceAnswer<JsonObject>.narrow(
        read: (JsonObject) -> ServiceAnswer<T>,
    ): ServiceAnswer<T> = when (this) {
        is ServiceAnswer.Answered -> read(value)
        is ServiceAnswer.Refused -> ServiceAnswer.Refused(refusal)
        is ServiceAnswer.Unreachable -> ServiceAnswer.Unreachable(endpoint, detail)
        is ServiceAnswer.Unreadable -> ServiceAnswer.Unreadable(detail)
        ServiceAnswer.TimedOut -> ServiceAnswer.TimedOut
    }

    /**
     * [narrow] callable from the operations of a provider session, which live apart from this
     * class with the client as their receiver.
     */
    internal fun <T> narrowAnswer(
        answer: ServiceAnswer<JsonObject>,
        read: (JsonObject) -> ServiceAnswer<T>,
    ): ServiceAnswer<T> = answer.narrow(read)
}

/**
 * The street read on a connection of its own.
 *
 * The connection is closed when the street ends and when the street is
 * closed, and closing it twice is not an error: the client's "I am done" and
 * the service's "the street is over" are the same event seen from two sides.
 */
private class SocketServiceStreet(
    private val channel: ServiceChannel,
) : ServiceStreet {

    private var ended = false

    override fun next(): ServiceStreetItem? {
        if (ended) return null
        return when (val read = channel.readLine()) {
            is ServiceRead.Line -> {
                when (val decoded = ServiceCodec.decodeLine(read.text)) {
                    is ServiceLine.Record -> ServiceStreetItem.Record(decoded.cursor, decoded.record, decoded.hasMore)
                    is ServiceLine.End -> {
                        ended = true
                        ServiceStreetItem.End(decoded.reason, decoded.cursor)
                    }
                    is ServiceLine.Refused -> {
                        ended = true
                        ServiceStreetItem.Refused(decoded.refusal)
                    }
                    is ServiceLine.Answered -> {
                        ended = true
                        null
                    }
                    null -> {
                        ended = true
                        null
                    }
                }
            }
            ServiceRead.Closed -> {
                ended = true
                null
            }
            ServiceRead.TimedOut -> {
                ended = true
                null
            }
        }
    }

    override fun close() {
        ended = true
        channel.close()
    }
}

/**
 * The connection over a Unix socket.
 *
 * ## Why the socket and not a stream
 *
 * The service speaks on a Unix socket, and the client speaks on the same
 * one. A TCP client would be a channel that does not exist, and an
 * abstraction for it would be a promise the contract cannot keep.
 */
internal object UnixServiceChannels : ServiceChannelFactory {

    override fun open(endpoint: Path, deadlineMillis: Long?): ServiceChannel {
        val channel = SocketChannel.open(java.net.StandardProtocolFamily.UNIX)
        try {
            // The connection is opened BLOCKING: a non-blocking connect
            // returns before the peer is there, and the client would have to
            // finish the handshake itself.
            channel.connect(UnixDomainSocketAddress.of(endpoint))
        } catch (failure: IOException) {
            channel.close()
            throw failure
        }
        // A channel that is registered with a selector has to be
        // non-blocking: the JDK refuses the registration otherwise, and the
        // selector is what carries the deadline.
        channel.configureBlocking(false)
        val selector = Selector.open()
        return SocketChannelServiceChannel(channel, selector, deadlineMillis)
    }
}

/**
 * One connection of a Unix socket.
 *
 * The deadline is applied to the READING, through a selector: a Unix socket
 * does not carry a read timeout of its own, and a client that promised a
 * deadline it cannot keep is a client that hangs.
 */
private class SocketChannelServiceChannel(
    private val channel: SocketChannel,
    private val selector: Selector,
    private val deadlineMillis: Long?,
) : ServiceChannel {

    /** The key of this connection in the selector. */
    private val key: SelectionKey = channel.register(selector, SelectionKey.OP_READ)

    private val buffer = ByteBuffer.allocate(ServiceProtocol.MAX_LINE_BYTES)
    private val pending = StringBuilder()

    override fun write(line: String) {
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        val outgoing = ByteBuffer.wrap(bytes)
        while (outgoing.hasRemaining()) {
            if (channel.write(outgoing) == 0) {
                // The socket's buffer is full: wait until it can take more.
                await(SelectionKey.OP_WRITE, null)
            }
        }
    }

    override fun readLine(): ServiceRead {
        while (true) {
            val newline = pending.indexOf('\n')
            if (newline >= 0) {
                val line = pending.substring(0, newline)
                pending.delete(0, newline + 1)
                return ServiceRead.Line(line)
            }
            if (!await(SelectionKey.OP_READ, deadlineMillis)) return ServiceRead.TimedOut
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) return ServiceRead.Closed
            if (read == 0) continue
            pending.append(String(buffer.array(), 0, read, StandardCharsets.UTF_8))
        }
    }

    /**
     * Waits for the connection to be ready for [op], honouring the deadline.
     *
     * The interest of the key is set to [op] and to nothing else before
     * every wait: a connection that is always writable would otherwise wake
     * the selector for a read that is not ready yet.
     *
     * `false` means the deadline went by: the connection is still open and
     * the client decides what to do with it.
     */
    private fun await(op: Int, timeoutMillis: Long?): Boolean {
        key.interestOps(op)
        val ready = if (timeoutMillis == null) selector.select() else selector.select(timeoutMillis)
        selector.selectedKeys().clear()
        return ready > 0
    }

    override fun close() {
        try {
            channel.close()
        } finally {
            selector.close()
        }
    }
}

/** The string [key] holds, or null when it does not hold a string. */
private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

/**
 * The configuration the answer carries, or null when the answer carries one
 * that cannot be read.
 *
 * An ABSENT field is read as an EMPTY configuration, and that is the whole
 * point of the reading: a service that does not know the field leaves it
 * out, and the client that sent a configuration has to see the difference.
 * A field that is present and is not an object of primitives is `null`,
 * because a value the client cannot read is not a value it may compare.
 */
private fun JsonObject.configuration(): Map<String, String>? {
    val element = this["configuration"] ?: return emptyMap()
    val entries = element as? JsonObject ?: return null
    val values = LinkedHashMap<String, String>()
    for ((name, value) in entries) {
        val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
        values[name] = text
    }
    return values
}

/**
 * The parameter values the answer carries, or null when the answer carries
 * ones that cannot be read.
 *
 * The reading is the configuration's, for the same reason: an ABSENT field is
 * read as NO values, so a service that does not know the field leaves it out
 * and the client that sent values sees the difference instead of a silent
 * success.
 */
private fun JsonObject.parameters(): Map<String, String>? {
    val element = this["parameters"] ?: return emptyMap()
    val entries = element as? JsonObject ?: return null
    val values = LinkedHashMap<String, String>()
    for ((name, value) in entries) {
        val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
        values[name] = text
    }
    return values
}

/**
 * The stash import names the answer carries, or null when it carries ones that cannot be read.
 * An ABSENT field is NO names, so a service that does not know the field is told apart from one
 * that placed the imports.
 */
private fun JsonObject.stashImports(): List<String>? {
    val element = this["stashes"] ?: return emptyList()
    val entries = element as? JsonArray ?: return null
    return entries.map { entry -> (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
}

/**
 * The sensitive parameter NAMES the answer carries, or null when it carries ones that cannot
 * be read. An ABSENT field is NO names —the start that always was— so a service that does not
 * know the field is told apart from one that honoured the declaration, and the values are
 * never read here at all: the echo of a sensitive declaration is names only.
 */
private fun JsonObject.sensitiveParameters(): List<String>? {
    val element = this["sensitiveParameters"] ?: return emptyList()
    val entries = element as? JsonArray ?: return null
    return entries.map { entry -> (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
}

/** The text [key] holds, or null when it holds a null, nothing, or something that is not a primitive. */
private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** The number [key] holds, or null when it holds a null, nothing, or something that is not a number. */
private fun JsonObject.number(key: String): Long? = text(key)?.toLongOrNull()

/**
 * The question this object describes, or null when it lacks a mandatory fact.
 *
 * The optional facts —the label, the declared submitter and the expiry— are
 * read as absent when they are null or missing. The mandatory ones are not
 * defaulted: a question that cannot say which operation it is cannot be
 * answered, and showing it would invite an answer that names nothing.
 */
private fun JsonObject.question(): ServiceInputQuestion? {
    return ServiceInputQuestion(
        opId = text("opId") ?: return null,
        message = text("message") ?: return null,
        ok = text("ok") ?: return null,
        id = text("id"),
        declaredSubmitter = text("declaredSubmitter"),
        publishedAtMs = number("publishedAtMs") ?: return null,
        expiresAtMs = number("expiresAtMs"),
    )
}

/** The boolean [key] holds, or null when it does not hold one. */
private fun JsonObject.boolean(key: String): Boolean? =
    this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

/** The long [key] holds, or null when it does not hold one. */
private fun JsonObject.long(key: String): Long? =
    this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
