package dev.rubentxu.pipeline.v2.service

import java.io.IOException

/**
 * The owner of one subscription's reading state: its channel, whether the
 * street is over, and the closing of that channel.
 *
 * A subscription has exactly one reader, and that reader decides what the
 * next read is and when the connection is done. Three facts make the street
 * over, and each of them closes the channel exactly once:
 *
 * - an end or a refusal line, which is still DELIVERED as the last item —
 *   the line that ends the street is read and mapped before the channel is
 *   closed, so the last record is never lost to the closing;
 * - a connection that closed or a deadline that went by, which deliver no
 *   item and leave no socket open behind them;
 * - the caller's own [close], the client's "I am done".
 *
 * Closing twice is not an error and does not reach the channel twice: the
 * street ending and the caller closing are the same event seen from two
 * sides, and the state records that it already happened. Reading after the
 * street is over delivers nothing and reads nothing more.
 */
internal class SubscriptionReaderState(
    private val channel: ServiceChannel,
) : ServiceStreet {

    /** Whether no further item will be delivered. */
    private var terminated = false

    /** Whether the channel's own close has already been claimed. */
    private var channelClosed = false

    override fun next(): ServiceStreetItem? {
        if (terminated) return null
        return when (val read = channel.readLine()) {
            is ServiceRead.Line -> when (val decoded = ServiceCodec.decodeLine(read.text)) {
                is ServiceLine.Record -> ServiceStreetItem.Record(decoded.cursor, decoded.record, decoded.hasMore)
                is ServiceLine.End -> terminate(ServiceStreetItem.End(decoded.reason, decoded.cursor))
                is ServiceLine.Refused -> terminate(ServiceStreetItem.Refused(decoded.refusal))
                is ServiceLine.Answered -> terminate(null)
                null -> terminate(null)
            }
            ServiceRead.Closed -> terminate(null)
            ServiceRead.TimedOut -> terminate(null)
        }
    }

    override fun close() {
        terminated = true
        if (claimChannelClose()) {
            channel.close()
        }
    }

    /**
     * Ends the street with [item] as its last fact, closing the channel on
     * the way out.
     *
     * The item is decided before the channel is touched, and a failure to
     * close does not take it back: the end of the street is a fact the
     * caller is owed even when the socket's own goodbye fails.
     */
    private fun terminate(item: ServiceStreetItem?): ServiceStreetItem? {
        terminated = true
        if (claimChannelClose()) {
            try {
                channel.close()
            } catch (_: IOException) {
                // The last item stands: closing is the state's bookkeeping,
                // not part of what the street delivered.
            }
        }
        return item
    }

    /** Claims the channel's one close, or reports that it was claimed already. */
    private fun claimChannelClose(): Boolean {
        if (channelClosed) return false
        channelClosed = true
        return true
    }
}
