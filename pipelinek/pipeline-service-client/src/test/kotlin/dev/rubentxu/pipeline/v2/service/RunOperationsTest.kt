package dev.rubentxu.pipeline.v2.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The run operations: a run request in, a run answer out.
 *
 * ## The guarantee under trial
 *
 * A start and a cancel keep the keys they carry and the deadline they travel under, through the
 * narrow port the operations depend on: the idempotency key of the start and the run and reason
 * of the cancel arrive on the wire line the exchange wrote, and the deadline the client was built
 * with is the deadline the port was opened with. A port that cannot be opened is
 * [ServiceAnswer.Unreachable] after ONE attempt —a start is never retried as if it were a
 * query— and a sensitive start whose support the service does not declare is never sent at all.
 *
 * ## The capacity this serves
 *
 * A consumer compares the operations it had with the ones it has now through the same port: the
 * recording factory below stands where a connection would stand, and the real adapter behind
 * that factory is exercised by the client's own protocol lane, which asks through this same
 * owner unchanged.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class RunOperationsTest {

    @Test
    fun `a start keeps its idempotency key and the deadline it travels under`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"answer","result":{"runId":"run-1",""" +
                    """"correlationId":"corr-1","ownerId":"owner-1","startedAtMs":1700}}""",
            ),
        )
        val factory = RecordingFactory(listOf(channel))

        val answer = operations(factory).startRun(
            script = "build.kts",
            workspace = "scratch",
            idempotencyKey = "key-1",
            configuration = emptyMap(),
            parameters = emptyMap(),
            parameterContract = emptyList(),
            configurationProvider = null,
            credentialProvider = null,
            stashes = emptyList(),
            toolProvider = null,
            sensitiveParameters = emptyList(),
        )

        val started = assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value
        assertEquals(
            ServiceRunStart("run-1", "corr-1", "owner-1", 1700L),
            started,
            "the answer of a start is the identity of the run that started",
        )
        assertEquals(
            """{"schema":"pipelinek.service/2","auth":"token-1","op":"run.start",""" +
                """"script":"build.kts","workspace":"scratch","idempotencyKey":"key-1"}""",
            channel.written.single(),
            "the start did not carry its idempotency key on the wire",
        )
        assertEquals(1, factory.openCount, "the start travelled more than once")
        assertEquals(ENDPOINT, factory.endpoint, "the start travelled to another endpoint")
        assertEquals(2500L, factory.deadlineMillis, "the start did not keep the deadline it was built with")
        assertEquals(1, channel.closeCount, "an answered start left its connection open")
    }

    @Test
    fun `a cancel keeps the run and its reason under the same deadline`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"answer","result":{"runId":"run-1",""" +
                    """"outcome":"cancelled","terminalAtMs":1700}}""",
            ),
        )
        val factory = RecordingFactory(listOf(channel))

        val answer = operations(factory).cancelRun("run-1", "because")

        val cancelled = assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value
        assertEquals(
            ServiceRunCancel("run-1", "cancelled", 1700L),
            cancelled,
            "the answer of a cancellation is the terminal that was recorded",
        )
        assertEquals(
            """{"schema":"pipelinek.service/2","auth":"token-1","op":"run.cancel",""" +
                """"runId":"run-1","reason":"because"}""",
            channel.written.single(),
            "the cancel did not carry the run and its reason on the wire",
        )
        assertEquals(1, factory.openCount, "the cancel travelled more than once")
        assertEquals(ENDPOINT, factory.endpoint, "the cancel travelled to another endpoint")
        assertEquals(2500L, factory.deadlineMillis, "the cancel did not keep the deadline it was built with")
        assertEquals(1, channel.closeCount, "an answered cancel left its connection open")
    }

    @Test
    fun `a start the port cannot open is unreachable once and is not retried`() {
        val factory = RecordingFactory(emptyList(), failing = true)

        val answer = operations(factory).startRun(
            script = "build.kts",
            workspace = null,
            idempotencyKey = "key-1",
            configuration = emptyMap(),
            parameters = emptyMap(),
            parameterContract = emptyList(),
            configurationProvider = null,
            credentialProvider = null,
            stashes = emptyList(),
            toolProvider = null,
            sensitiveParameters = emptyList(),
        )

        val unreachable = assertInstanceOf(ServiceAnswer.Unreachable::class.java, answer)
        assertEquals(ENDPOINT.toString(), unreachable.endpoint)
        assertTrue(unreachable.detail.isNotBlank(), "the negative carries no detail")
        assertEquals(1, factory.openCount, "the failed start was sent again as if it were a query")
    }

    @Test
    fun `a sensitive start is not sent when the service does not declare support`() {
        val channel = RecordingChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"answer",""" +
                    """"result":{"schema":"pipelinek.service/2","productVersion":"1.2.3"}}""",
            ),
        )
        val factory = RecordingFactory(listOf(channel))

        val answer = operations(factory).startRun(
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            configuration = emptyMap(),
            parameters = mapOf("secret" to "a-value"),
            parameterContract = emptyList(),
            configurationProvider = null,
            credentialProvider = null,
            stashes = emptyList(),
            toolProvider = null,
            sensitiveParameters = listOf("secret"),
        )

        assertInstanceOf(ServiceAnswer.Unreadable::class.java, answer)
        assertEquals(1, factory.openCount, "the start was sent without the declared support")
        assertTrue(
            channel.written.single().contains(""""op":"version""""),
            "the only line written was not the version question that negotiates the support",
        )
    }

    /**
     * The run operations on an exchange built over [factory].
     */
    private fun operations(factory: ServiceChannelFactory): RunOperations = RunOperations(
        ServiceExchange(ENDPOINT, "token-1", 2500L, ServiceProtocol.SCHEMA, factory),
        ServiceProtocol.SCHEMA,
    )

    private companion object {
        val ENDPOINT: Path = Path.of("/tmp/service.sock")
    }

    /**
     * A factory that hands out its channels in order and records how it was opened.
     */
    private class RecordingFactory(
        private val channels: List<ServiceChannel>,
        private val failing: Boolean = false,
    ) : ServiceChannelFactory {

        var openCount = 0
        var endpoint: Path? = null
        var deadlineMillis: Long? = null

        private var index = 0

        override fun open(endpoint: Path, deadlineMillis: Long?): ServiceChannel {
            openCount += 1
            this.endpoint = endpoint
            this.deadlineMillis = deadlineMillis
            if (failing) throw IOException("no service at the endpoint")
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
