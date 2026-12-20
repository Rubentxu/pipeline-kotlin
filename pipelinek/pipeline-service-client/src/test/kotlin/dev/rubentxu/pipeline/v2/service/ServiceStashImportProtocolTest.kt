package dev.rubentxu.pipeline.v2.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * The stash imports of `run.start` on the wire, and the client that sends them.
 *
 * - The names travel as an array, in order, and a start without them is the line it always was.
 * - A field that is not an array of bounded, non-empty texts is a malformed request.
 * - The client reads an answer that does not echo the names it sent as unreadable: a service
 *   that does not know the field started the run without them.
 */
class ServiceStashImportProtocolTest {

    @Test
    fun `the names travel in order and decode as they were sent`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            stashes = listOf("imports/b", "imports/a"),
        )

        val line = ServiceCodec.encode(request)

        assertTrue(line.contains(""""stashes":["imports/b","imports/a"]"""), line)
        val decoded = assertInstanceOf(ServiceDecoding.Decoded::class.java, ServiceCodec.decode(line)).request
        assertEquals(request, decoded)
    }

    @Test
    fun `a start without stash imports is the line it always was`() {
        val line = ServiceCodec.encode(
            ServiceRequest.StartRun(ServiceProtocol.SCHEMA, "build.kts", null, null),
        )

        assertFalse(line.contains("stashes"), line)
    }

    @Test
    fun `a field that is not an array of bounded non-empty names is malformed`() {
        val tooMany = (0..ServiceProtocol.MAX_STASH_IMPORTS).joinToString(",") { "\"s$it\"" }
        val malformed = listOf(
            """"stashes":"imports/a"""",
            """"stashes":[""]""",
            """"stashes":[1]""",
            """"stashes":[null]""",
            """"stashes":["${"n".repeat(ServiceProtocol.MAX_WORKSPACE_NAME_LENGTH + 1)}"]""",
            """"stashes":[$tooMany]""",
        )

        for (field in malformed) {
            val line = """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",$field}"""
            assertEquals(ServiceDecoding.Refused(ServiceRefusal.MalformedRequest), ServiceCodec.decode(line), field)
        }
    }

    @Test
    fun `an answer that echoes the names is a start and one that does not is unreadable`() {
        val echoed = answer(""","stashes":["imports/a"]""")
        val silent = answer("")

        val started = client(echoed).startRun("build.kts", stashes = listOf("imports/a"))
        val ignored = client(silent).startRun("build.kts", stashes = listOf("imports/a"))

        val answered = assertInstanceOf(ServiceAnswer.Answered::class.java, started).value
        assertEquals("run-1", assertInstanceOf(ServiceRunStart::class.java, answered).runId)
        assertInstanceOf(ServiceAnswer.Unreadable::class.java, ignored)
        assertTrue(echoed.written.single().contains(""""stashes":["imports/a"]"""))
    }

    private fun answer(extra: String) = FakeChannel(
        """{"schema":"pipelinek.service/2","kind":"answer","result":{"runId":"run-1",""" +
            """"correlationId":"corr-1","ownerId":"owner-1","startedAtMs":1700$extra}}""",
    )

    private fun client(channel: ServiceChannel): ServiceClient = ServiceClient(
        endpoint = Path.of("/tmp/service.sock"),
        credential = "token-1",
        deadline = null,
        schema = ServiceProtocol.SCHEMA,
        channels = { _, _ -> channel },
    )

    private class FakeChannel(private val line: String) : ServiceChannel {
        val written = mutableListOf<String>()
        private var answered = false

        override fun write(line: String) {
            written += line
        }

        override fun readLine(): ServiceRead =
            if (answered) ServiceRead.Closed else ServiceRead.Line(line).also { answered = true }

        override fun close() = Unit
    }
}
