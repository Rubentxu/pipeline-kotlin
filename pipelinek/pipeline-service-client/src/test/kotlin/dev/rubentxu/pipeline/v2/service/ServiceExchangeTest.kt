package dev.rubentxu.pipeline.v2.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * One exchange with the service: a request and its deadline in, an answer out.
 *
 * ## The guarantee under trial
 *
 * An inaccessible channel and an invalid answer are told apart, and neither
 * leaves its connection open. No channel at the endpoint, a write the peer
 * refuses and a peer that closes without answering are
 * [ServiceAnswer.Unreachable]; a line that is not an answer of this protocol
 * and an answer that speaks another schema are [ServiceAnswer.Unreadable];
 * a deadline that goes by is [ServiceAnswer.TimedOut]. Collapsing them
 * would leave a caller unable to tell "start the service" from "upgrade
 * it", which act nothing alike.
 *
 * ## The capacity this serves
 *
 * Every question of the client travels this one tramo. A consumer compares
 * the exchange it had with the one it has now through the same port the
 * client is built on: the double below stands where a connection would
 * stand, and the real adapter behind the factory is exercised by the
 * client's own lane, which asks through this exchange unchanged.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ServiceExchangeTest {

    @Test
    fun `an answered line comes back as the answer and closes the channel once`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"answer",""" +
                    """"result":{"schema":"pipelinek.service/2","productVersion":"1.2.3"}}""",
            ),
        )

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        val answered =
            assertInstanceOf(ServiceAnswer.Answered::class.java, answer) as ServiceAnswer.Answered<JsonObject>
        assertEquals("1.2.3", answered.value.text("productVersion"))
        assertEquals(
            """{"schema":"pipelinek.service/2","auth":"token-1","op":"version"}""",
            channel.written.single(),
            "the exchange wrote a line of its own instead of the wire's line",
        )
        assertEquals(1, channel.closeCount, "an answered exchange left its connection open")
    }

    @Test
    fun `a channel that cannot be opened is unreachable and not unreadable`() {
        val answer = exchange(failingFactory = true).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        val unreachable = assertInstanceOf(ServiceAnswer.Unreachable::class.java, answer)
        assertEquals(ENDPOINT.toString(), unreachable.endpoint)
        assertTrue(unreachable.detail.isNotBlank(), "the negative carries no detail")
    }

    @Test
    fun `a write the peer refuses is unreachable, closes the channel and reads nothing`() {
        val channel = RecordingChannel(listOf(), failOnWrite = true)

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        assertInstanceOf(ServiceAnswer.Unreachable::class.java, answer)
        assertEquals(1, channel.closeCount, "a failed exchange left its connection open")
        assertEquals(0, channel.readCount, "a failed write still read an answer")
    }

    @Test
    fun `a peer that closes without answering is unreachable`() {
        val channel = RecordingChannel(listOf())

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        val unreachable = assertInstanceOf(ServiceAnswer.Unreachable::class.java, answer)
        assertTrue(
            unreachable.detail.contains("closed the connection"),
            "the negative does not say the peer closed: ${unreachable.detail}",
        )
        assertEquals(1, channel.closeCount)
    }

    @Test
    fun `a line that is not an answer is unreadable and not unreachable`() {
        val channel = RecordingChannel(listOf("""{"kind":"answer","result":{}}"""))

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        val unreadable = assertInstanceOf(ServiceAnswer.Unreadable::class.java, answer)
        assertTrue(unreadable.detail.isNotBlank(), "the negative carries no detail")
        assertEquals(1, channel.closeCount, "an unreadable exchange left its connection open")
    }

    @Test
    fun `an answer of another schema is unreadable and names that schema`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/9","kind":"answer",""" +
                    """"result":{"schema":"pipelinek.service/9","productVersion":"9.9.9"}}""",
            ),
        )

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        val unreadable = assertInstanceOf(ServiceAnswer.Unreadable::class.java, answer)
        assertTrue(
            unreadable.detail.contains("pipelinek.service/9"),
            "the negative does not name the schema that came back: ${unreadable.detail}",
        )
        assertEquals(1, channel.closeCount)
    }

    @Test
    fun `a refusal comes back refused and closes the channel once`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"refused",""" +
                    """"refusal":{"kind":"unknown-run","runId":"run-1"}}""",
            ),
        )

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        val refused = assertInstanceOf(ServiceAnswer.Refused::class.java, answer)
        assertEquals(ServiceRefusal.UnknownRun("run-1"), refused.refusal)
        assertEquals(1, channel.closeCount)
    }

    @Test
    fun `a deadline that goes by is timed out and closes the channel once`() {
        val channel = RecordingChannel(listOf(), reads = ServiceRead.TimedOut)

        val answer = exchange(channel).ask(ServiceRequest.Version(ServiceProtocol.SCHEMA))

        assertEquals(ServiceAnswer.TimedOut, answer)
        assertEquals(1, channel.closeCount, "a timed-out exchange left its connection open")
    }

    @Test
    fun `a street opens on its own channel, hand over included`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"record",""" +
                    """"cursor":"evt-cursor-v1:run-1:1","hasMore":true,"record":{"type":"event"}}""",
                """{"schema":"pipelinek.service/2","kind":"end",""" +
                    """"reason":"terminal-observed","cursor":"evt-cursor-v1:run-1:2"}""",
            ),
        )

        val opened = exchange(channel).street(
            ServiceSubscriptionRequest.EventsFollow(ServiceProtocol.SCHEMA, "run-1", null),
        )

        val street = assertInstanceOf(ServiceAnswer.Answered::class.java, opened).value as ServiceStreet
        assertTrue(channel.written.single().contains("\"runId\":\"run-1\""))
        assertInstanceOf(ServiceStreetItem.Record::class.java, street.next())
        assertInstanceOf(ServiceStreetItem.End::class.java, street.next())
        assertEquals(1, channel.closeCount, "the street's end did not close the handed-over channel")
    }

    @Test
    fun `a street whose write fails is unreachable and closes the channel once`() {
        val channel = RecordingChannel(listOf(), failOnWrite = true)

        val opened = exchange(channel).street(
            ServiceSubscriptionRequest.EventsFollow(ServiceProtocol.SCHEMA, "run-1", null),
        )

        assertInstanceOf(ServiceAnswer.Unreachable::class.java, opened)
        assertEquals(1, channel.closeCount, "a failed street left its connection open")
    }

    /** An exchange at [ENDPOINT] over [channel], or over a factory that refuses to open. */
    private fun exchange(channel: ServiceChannel? = null, failingFactory: Boolean = false): ServiceExchange =
        ServiceExchange(
            endpoint = ENDPOINT,
            credential = "token-1",
            deadlineMillis = null,
            schema = ServiceProtocol.SCHEMA,
            channels = { _, _ ->
                if (failingFactory) throw IOException("no service at the endpoint")
                channel ?: throw IOException("no service at the endpoint")
            },
        )

    /**
     * A connection that answers with the lines it was given, counts its
     * reads and closes, and can refuse the write.
     */
    private class RecordingChannel(
        private val lines: List<String>,
        private val reads: ServiceRead = ServiceRead.Closed,
        private val failOnWrite: Boolean = false,
    ) : ServiceChannel {

        /** The lines the exchange wrote. */
        val written = mutableListOf<String>()

        /** How many times the connection was read. */
        var readCount = 0
            private set

        /** How many times the connection was closed. */
        var closeCount = 0
            private set

        private var index = 0

        override fun write(line: String) {
            if (failOnWrite) throw IOException("the service closed the connection")
            written += line
        }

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

    private companion object {
        val ENDPOINT: Path = Path.of("/tmp/service.sock")
    }
}
