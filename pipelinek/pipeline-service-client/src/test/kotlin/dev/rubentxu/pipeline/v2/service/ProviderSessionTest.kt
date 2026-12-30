package dev.rubentxu.pipeline.v2.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The provider session: a session identifier and a poll in, a question or an acknowledgement out.
 *
 * ## The guarantee under trial
 *
 * A configuration session and a credential session travel the same tramo through the narrow port
 * the session depends on: register, poll, answer or grant, and close arrive on the wire once
 * each, under the deadline the client was built with, and each connection is closed after its
 * answer. Closing after an answer that failed sends the close and nothing else: a concession
 * already handed over is never sent again as if the close were a retry of the answer.
 *
 * ## The capacity this serves
 *
 * A consumer compares the session operations it had with the ones it has now through the same
 * port: the recording factory below stands where a connection would stand, and the real adapter
 * behind that factory is exercised by the protocol lanes of both session families, which ask
 * through this same owner unchanged.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ProviderSessionTest {

    @Test
    fun `a configuration session registers, is asked, answers and closes once each`() {
        val channels = listOf(
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","leaseMillis":15000}"""))),
            RecordingChannel(
                listOf(answered("""{"state":"asked","requestId":"request-1","keys":["REGION"]}""")),
            ),
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","outcome":"answered"}"""))),
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","outcome":"closed"}"""))),
        )
        val factory = RecordingFactory(channels)
        val session = session(factory)

        val registered = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            session.registerProvider("vault", listOf(ServiceProviderKey("REGION", "string", "non-secret"))),
        ).value
        assertEquals(ServiceProviderSession("session-1", 15000L), registered)

        val asked = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            session.pollProvider("session-1", 100L),
        ).value
        assertEquals(ServiceProviderPoll.Asked("request-1", listOf("REGION")), asked)

        val answered = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            session.answerProvider("session-1", "request-1", "r7", mapOf("REGION" to "eu")),
        ).value
        assertEquals(ServiceProviderAck("session-1", "answered"), answered)

        val closed = assertInstanceOf(
            ServiceAnswer.Answered::class.java,
            session.closeProvider("session-1"),
        ).value
        assertEquals(ServiceProviderAck("session-1", "closed"), closed)

        val lines = channels.flatMap { it.written }
        assertEquals(4, lines.size, "the session sent questions nobody asked for")
        assertTrue(lines[0].contains(""""op":"config.provider.register""""), lines[0])
        assertTrue(lines[1].contains(""""op":"config.provider.poll""""), lines[1])
        assertTrue(lines[2].contains(""""op":"config.provider.answer""""), lines[2])
        assertTrue(lines[2].contains(""""values":{"REGION":"eu"}"""), lines[2])
        assertTrue(lines[3].contains(""""op":"config.provider.close""""), lines[3])
        assertEquals(4, factory.openCount)
        assertEquals(ENDPOINT, factory.endpoint)
        assertEquals(2500L, factory.deadlineMillis)
        channels.forEach { channel ->
            assertEquals(1, channel.closeCount, "a session question left its connection open")
        }
    }

    @Test
    fun `a credential session registers, is asked, grants and closes once each`() {
        val value = "bytes-of-a-credential".toByteArray(Charsets.UTF_8)
        val channels = listOf(
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","leaseMillis":15000}"""))),
            RecordingChannel(
                listOf(
                    answered(
                        """{"state":"asked","requestId":"request-1","correlationId":"corr-1",""" +
                            """"credentialId":"deploy-token","kind":"string"}""",
                    ),
                ),
            ),
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","outcome":"answered"}"""))),
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","outcome":"closed"}"""))),
        )
        val factory = RecordingFactory(channels)
        val session = session(factory)

        assertEquals(
            ServiceProviderSession("session-1", 15000L),
            assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                session.registerCredentialProvider("vault"),
            ).value,
        )
        assertEquals(
            ServiceCredentialPoll.Asked("request-1", "corr-1", "deploy-token", "string"),
            assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                session.pollCredentialProvider("session-1", 100L),
            ).value,
        )
        assertEquals(
            ServiceProviderAck("session-1", "answered"),
            assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                session.grantCredential("session-1", "request-1", value),
            ).value,
        )
        assertEquals(
            ServiceProviderAck("session-1", "closed"),
            assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                session.closeCredentialProvider("session-1"),
            ).value,
        )

        val lines = channels.flatMap { it.written }
        assertEquals(4, lines.size, "the session sent questions nobody asked for")
        assertTrue(lines[0].contains(""""op":"credential.provider.register""""), lines[0])
        assertTrue(lines[1].contains(""""op":"credential.provider.poll""""), lines[1])
        assertTrue(lines[2].contains(""""op":"credential.provider.answer""""), lines[2])
        assertTrue(lines[2].contains(""""decision":"grant""""), lines[2])
        assertTrue(
            lines[2].contains("\"value\":\"" + Base64.getEncoder().encodeToString(value) + "\""),
            "the bytes did not arrive as they left",
        )
        assertTrue(lines[3].contains(""""op":"credential.provider.close""""), lines[3])
        channels.forEach { channel ->
            assertEquals(1, channel.closeCount, "a session question left its connection open")
        }
    }

    @Test
    fun `closing after a failed grant does not hand the credential over a second time`() {
        val channels = listOf(
            RecordingChannel(listOf(answered("""{"sessionId":"session-1"}"""))),
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","outcome":"closed"}"""))),
        )
        val factory = RecordingFactory(channels)
        val session = session(factory)
        val value = "bytes-of-a-credential".toByteArray(Charsets.UTF_8)

        val granted = session.grantCredential("session-1", "request-1", value)

        assertInstanceOf(
            ServiceAnswer.Unreadable::class.java,
            granted,
            "an acknowledgement without its outcome is not a concession read back",
        )
        assertEquals(
            ServiceProviderAck("session-1", "closed"),
            assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                session.closeCredentialProvider("session-1"),
            ).value,
        )

        val lines = channels.flatMap { it.written }
        val answers = lines.filter { it.contains("\"op\":\"credential.provider.answer\"") }
        val closes = lines.filter { it.contains("\"op\":\"credential.provider.close\"") }
        assertEquals(1, answers.size, "the close after the error repeated the concession")
        assertEquals(1, closes.size, "the close did not travel exactly once")
        assertEquals(2, lines.size, "the session sent questions nobody asked for")
    }

    @Test
    fun `closing after a failed poll sends the close and no answer`() {
        val channels = listOf(
            RecordingChannel(listOf(answered("""{"state":"later"}"""))),
            RecordingChannel(listOf(answered("""{"sessionId":"session-1","outcome":"closed"}"""))),
        )
        val factory = RecordingFactory(channels)
        val session = session(factory)

        assertInstanceOf(
            ServiceAnswer.Unreadable::class.java,
            session.pollProvider("session-1", 100L),
            "a poll answered in a shape nobody asked for is not a question",
        )
        assertEquals(
            ServiceProviderAck("session-1", "closed"),
            assertInstanceOf(
                ServiceAnswer.Answered::class.java,
                session.closeProvider("session-1"),
            ).value,
        )

        val lines = channels.flatMap { it.written }
        assertEquals(2, lines.size, "the close after the error sent more than the close")
        assertTrue(lines[0].contains(""""op":"config.provider.poll""""), lines[0])
        assertTrue(lines[1].contains(""""op":"config.provider.close""""), lines[1])
    }

    /**
     * The provider session on an exchange built over [factory].
     */
    private fun session(factory: ServiceChannelFactory): ProviderSession = ProviderSession(
        ServiceExchange(ENDPOINT, "token-1", 2500L, ServiceProtocol.SCHEMA, factory),
        ServiceProtocol.SCHEMA,
    )

    private fun answered(result: String): String =
        """{"schema":"pipelinek.service/2","kind":"answer","result":$result}"""

    private companion object {
        val ENDPOINT: Path = Path.of("/tmp/service.sock")
    }

    /**
     * A factory that hands out its channels in order and records how it was opened.
     */
    private class RecordingFactory(
        private val channels: List<ServiceChannel>,
    ) : ServiceChannelFactory {

        var openCount = 0
        var endpoint: Path? = null
        var deadlineMillis: Long? = null

        private var index = 0

        override fun open(endpoint: Path, deadlineMillis: Long?): ServiceChannel {
            openCount += 1
            this.endpoint = endpoint
            this.deadlineMillis = deadlineMillis
            return channels[index++]
        }
    }

    /**
     * A connection that answers with the lines it was given and records what was written.
     */
    private class RecordingChannel(
        private val lines: List<String>,
    ) : ServiceChannel {

        val written = mutableListOf<String>()
        var closeCount = 0

        private var index = 0

        override fun write(line: String) {
            written += line
        }

        override fun readLine(): ServiceRead =
            if (index < lines.size) ServiceRead.Line(lines[index++]) else ServiceRead.Closed

        override fun close() {
            closeCount += 1
        }
    }
}
