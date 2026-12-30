package dev.rubentxu.pipeline.v2.application

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The tool broker of ONE run: it answers the tool requests of that run and of no other.
 *
 * ## What it decides, and in which order
 *
 * A request is judged in this order, and the order is the contract, because each step reveals
 * less than the one after it:
 *
 * 1. **The session.** The token of the request must be the token of this run. A process that
 *    does not hold it learns nothing else.
 * 2. **The port.** Only now is the provider of this run asked, and only for the requirement
 *    the request carries. The broker holds no installation and reads no descriptor from disk:
 *    where releases live is the provider's contract, not the broker's.
 *
 * ## Threads
 *
 * One thread accepts, and a small pool answers. A request answers on a connection of its own
 * and the connection closes after the answer, so a client that is slow occupies a worker for
 * at most the read deadline — an acquisition itself waits for the provider, bounded by the
 * provider's own deadline, which is shorter than the time the run waits for an answer.
 *
 * @param transport where the connections of the run arrive; the broker closes it.
 * @param sessionToken the token only this run holds.
 * @param port the provider of this run; the broker does NOT close it: the lease that owns the
 *   port closes it when the run is over.
 * @param readDeadlineMillis how long a client has to send its request line.
 * @param joinMillis how long a close waits for one step to end before naming it still running.
 */
// Open so a test can fail the close of this broker without opening a socket.
internal open class RunToolBroker(
    transport: ServiceTransport,
    sessionToken: String,
    private val port: ToolBrokerPort,
    readDeadlineMillis: Long = DEFAULT_READ_DEADLINE_MILLIS,
    joinMillis: Long = RunBrokerSkeleton.JOIN_MILLIS,
) : RunBrokerSkeleton(
    transport,
    sessionToken,
    "pipelinek-tool-broker-worker",
    "pipelinek-tool-broker-accept",
    readDeadlineMillis,
    joinMillis,
) {

    override val maxRequestLineBytes: Int = ToolBrokerWire.MAX_REQUEST_LINE_BYTES

    /** Starts answering. Returns this broker so that the caller can hold it in one expression. */
    fun start(): RunToolBroker {
        startAccepting()
        return this
    }

    /**
     * The answer line for [line], whatever [line] is.
     *
     * It never throws: a request the broker cannot judge is answered with the word that says
     * so, and a failure inside the broker is answered with the word that says THAT.
     */
    internal override fun answerFor(line: String): String =
        when (val reading = ToolBrokerWire.decodeRequest(line)) {
            ToolBrokerWire.RequestReading.Unreadable -> refusedWord(ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE)
            is ToolBrokerWire.RequestReading.Read -> judge(reading.request)
        }

    override fun unreadableLine(): String = refusedWord(ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE)

    override fun failureLine(): String = refusedWord(ToolBrokerWire.REFUSAL_BROKER_FAILED)

    private fun judge(request: ToolBrokerWire.Request): String {
        val presented = when (request) {
            is ToolBrokerWire.Request.Acquire -> request.token
            is ToolBrokerWire.Request.Release -> request.token
        }
        if (!isSessionToken(presented)) return refusedWord(ToolBrokerWire.REFUSAL_SESSION_NOT_RECOGNIZED)
        return try {
            when (request) {
                is ToolBrokerWire.Request.Acquire -> acquire(request)
                is ToolBrokerWire.Request.Release -> ToolBrokerWire.encodeReleased(port.release(request.idempotencyKey))
            }
        } catch (_: Exception) {
            refusedWord(ToolBrokerWire.REFUSAL_BROKER_FAILED)
        }
    }

    private fun acquire(request: ToolBrokerWire.Request.Acquire): String =
        when (val resolution = port.acquire(request.requirement, request.idempotencyKey, request.acquisitionOrdinal)) {
            is ToolResolution.Granted -> ToolBrokerWire.encodeGranted(resolution.revision, resolution.materialization)
            is ToolResolution.Refused -> ToolBrokerWire.encodeRefused(resolution.refusal)
        }

    private fun refusedWord(word: String): String = buildJsonObject {
        put("schema", ToolBrokerWire.SCHEMA)
        put("ok", false)
        put("refusal", word)
    }.toString()

    internal companion object {

        /** How long a client has to send its request line, in milliseconds. */
        const val DEFAULT_READ_DEADLINE_MILLIS: Long = RunBrokerSkeleton.DEFAULT_READ_DEADLINE_MILLIS
    }
}
