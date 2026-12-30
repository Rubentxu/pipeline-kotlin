package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.Path

/**
 * The owner of one exchange with the service: a request, the deadline it
 * travels under, and the answer that comes back — or the named negative
 * that stopped it.
 *
 * One request travels on one connection, and the connection is this
 * owner's to open and to close: [ask] closes the channel it opened on
 * every path, answered or not, so no socket is left behind by a question
 * that failed. A street is the same opening with a different ending: the
 * opened channel passes to the street that reads it
 * ([SubscriptionReaderState]) and to nobody else, and from that hand-over
 * the street owns the closing.
 *
 * The failures are translated HERE, next to the effect that failed, and
 * the translation is the contract: a channel that cannot be opened or
 * written to, and a peer that closes without answering, are
 * [ServiceAnswer.Unreachable] — there is no service to ask. A line that
 * arrives but is not an answer of this protocol, or that speaks another
 * schema, is [ServiceAnswer.Unreadable] — there is a service, and what it
 * said cannot be read as promised. A deadline that goes by is
 * [ServiceAnswer.TimedOut]. Keeping the three apart is what lets a caller
 * act on each one differently instead of comparing detail strings.
 */
internal class ServiceExchange(
    /** The socket of the service. */
    private val endpoint: Path,
    /** The authorization every request presents. */
    private val credential: String,
    /** How long an answer may take, or `null` when it may take as long as it takes. */
    private val deadlineMillis: Long?,
    /** The schema this exchange speaks. */
    private val schema: String,
    /** The seam the connections come from. */
    private val channels: ServiceChannelFactory,
) {

    /**
     * The answer of [request], on a connection of its own.
     *
     * One request per connection is the wire's rule, so every question opens
     * its own connection and closes it when it is answered.
     */
    fun ask(request: ServiceRequest): ServiceAnswer<JsonObject> {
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
     *
     * The opened channel passes to the street it opened for: this exchange
     * keeps no reference to it, and the street's own closing is the one
     * close the connection gets.
     */
    fun street(request: ServiceSubscriptionRequest): ServiceAnswer<ServiceStreet> {
        val channel = open() ?: return ServiceAnswer.Unreachable(endpoint.toString(), "no service at the endpoint")
        return try {
            channel.write(ServiceCodec.encode(request, credential))
            ServiceAnswer.Answered(SubscriptionReaderState(channel))
        } catch (failure: IOException) {
            channel.close()
            ServiceAnswer.Unreachable(endpoint.toString(), failure.message ?: failure.javaClass.simpleName)
        }
    }

    /**
     * A connection to the endpoint, or null when there is none.
     */
    private fun open(): ServiceChannel? = try {
        channels.open(endpoint, deadlineMillis)
    } catch (_: IOException) {
        null
    }
}
