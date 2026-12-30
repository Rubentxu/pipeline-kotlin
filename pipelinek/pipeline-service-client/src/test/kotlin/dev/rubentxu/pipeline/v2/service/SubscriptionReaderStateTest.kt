package dev.rubentxu.pipeline.v2.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * One subscription's reader state.
 *
 * ## The guarantee under trial
 *
 * The end of the street, a timeout and a repeated close do not lose the
 * last record and do not leave the connection open: the line that ends the
 * street is delivered as an item, the channel is closed exactly once
 * however the street ends, and no further read reaches it afterwards.
 *
 * ## The capacity this serves
 *
 * A consumer follows a run on a street it owns. When the service says the
 * street is over, the consumer still owes its caller that last fact; when
 * the caller says it is done, closing again at the end of a `use` block
 * must not close the socket a second time or reopen the reading.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SubscriptionReaderStateTest {

    @Test
    fun `records arrive in order and the end is the last delivered item`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"record",""" +
                    """"cursor":"evt-cursor-v1:run-1:1","hasMore":true,"record":{"type":"event"}}""",
                """{"schema":"pipelinek.service/2","kind":"end",""" +
                    """"reason":"terminal-observed","cursor":"evt-cursor-v1:run-1:2"}""",
            ),
        )
        val street = SubscriptionReaderState(channel)

        val record = assertInstanceOf(ServiceStreetItem.Record::class.java, street.next())
        assertEquals("evt-cursor-v1:run-1:1", record.cursor)
        val end = assertInstanceOf(ServiceStreetItem.End::class.java, street.next())
        assertEquals(ServiceEndReason.TerminalObserved, end.reason)
        assertEquals("evt-cursor-v1:run-1:2", end.cursor)

        assertNull(street.next(), "the street is over after its end")
        assertEquals(2, channel.readCount, "no read reaches the channel after the end")
        assertEquals(1, channel.closeCount, "the end closes the connection exactly once")
    }

    @Test
    fun `an end followed by repeated closes still delivers the last record and closes once`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"record",""" +
                    """"cursor":"evt-cursor-v1:run-1:7","hasMore":false,"record":{"type":"event"}}""",
                """{"schema":"pipelinek.service/2","kind":"end",""" +
                    """"reason":"terminal-observed","cursor":"evt-cursor-v1:run-1:8"}""",
            ),
        )
        val street = SubscriptionReaderState(channel)

        val record = assertInstanceOf(ServiceStreetItem.Record::class.java, street.next())
        assertEquals("evt-cursor-v1:run-1:7", record.cursor)
        assertInstanceOf(ServiceStreetItem.End::class.java, street.next())

        street.close()
        street.close()

        assertEquals(1, channel.closeCount, "the channel was closed more than once")
        assertNull(street.next())
        assertEquals(2, channel.readCount, "a close reopened the reading")
    }

    @Test
    fun `closing twice closes the channel once and reads nothing more`() {
        val channel = RecordingChannel(listOf())
        val street = SubscriptionReaderState(channel)

        street.close()
        street.close()

        assertEquals(1, channel.closeCount, "the channel was closed more than once")
        assertNull(street.next())
        assertEquals(0, channel.readCount, "a closed street still reads its channel")
    }

    @Test
    fun `a timeout ends the street and leaves no socket open`() {
        val channel = RecordingChannel(listOf(), reads = ServiceRead.TimedOut)
        val street = SubscriptionReaderState(channel)

        assertNull(street.next(), "a timeout delivered an item instead of ending the street")
        assertEquals(1, channel.closeCount, "a timed-out street left its connection open")

        assertNull(street.next())
        street.close()
        assertEquals(1, channel.closeCount, "the channel was closed more than once")
        assertEquals(1, channel.readCount, "the street read again after its timeout")
    }

    @Test
    fun `a refusal is delivered and closes the channel once`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"refused",""" +
                    """"refusal":{"kind":"invalid-cursor","cursor":"x","expected":"evt-cursor-v1"}}""",
            ),
        )
        val street = SubscriptionReaderState(channel)

        val refusal = assertInstanceOf(ServiceStreetItem.Refused::class.java, street.next())
        assertEquals(ServiceRefusal.InvalidCursor("x", "evt-cursor-v1"), refusal.refusal)
        assertEquals(1, channel.closeCount, "a refused street left its connection open")

        assertNull(street.next())
        assertEquals(1, channel.readCount, "the street read again after its refusal")
    }

    @Test
    fun `a peer that closes ends the street and closes the channel once`() {
        val channel = RecordingChannel(listOf())
        val street = SubscriptionReaderState(channel)

        assertNull(street.next())
        assertEquals(1, channel.closeCount, "a cut street left its connection open")

        street.close()
        assertEquals(1, channel.closeCount, "the channel was closed more than once")
    }

    /**
     * A connection that answers with the lines it was given and counts how
     * often it was read and closed.
     */
    private class RecordingChannel(
        private val lines: List<String>,
        private val reads: ServiceRead = ServiceRead.Closed,
    ) : ServiceChannel {

        /** How many times the connection was read. */
        var readCount = 0
            private set

        /** How many times the connection was closed. */
        var closeCount = 0
            private set

        private var index = 0

        override fun write(line: String) = Unit

        override fun readLine(): ServiceRead {
            readCount++
            if (index < lines.size) {
                return ServiceRead.Line(lines[index++])
            }
            return reads
        }

        override fun close() {
            closeCount++
        }
    }
}
