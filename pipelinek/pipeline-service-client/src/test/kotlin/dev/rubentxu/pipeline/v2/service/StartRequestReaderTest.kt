package dev.rubentxu.pipeline.v2.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The start line read through the public codec: a table of cases with no infrastructure.
 *
 * The guarantee under trial is the one the segregate reader must not move: a start line decodes
 * to the same request it always decoded to, a line of the wrong shape is refused as malformed,
 * a sensitive value never gains a textual representation, and the idempotency key a client
 * repeats is the key the service reads back.
 */
class StartRequestReaderTest {

    @Test
    fun `a start line decodes with every field it carries`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"workspace":"scratch","idempotencyKey":"key-1",""" +
                """"configuration":{"replicas":3,"dryRun":true},""" +
                """"parameters":{"target":"staging","apiToken":"s3cr3t-value"},""" +
                """"configurationProvider":{"provider":"vault","keys":["db"]},""" +
                """"credentialProvider":"vault-cred","toolProvider":"releases",""" +
                """"stashes":["seed"],"sensitiveParameters":["apiToken"]}""",
        )

        val start = startOf(decoded)
        assertEquals("build.kts", start.script)
        assertEquals("scratch", start.workspace)
        assertEquals("key-1", start.idempotencyKey)
        assertEquals(mapOf("replicas" to "3", "dryRun" to "true"), start.configuration)
        assertEquals(mapOf("target" to "staging", "apiToken" to "s3cr3t-value"), start.parameters)
        assertEquals(ServiceProviderReference("vault", listOf("db")), start.configurationProvider)
        assertEquals("vault-cred", start.credentialProvider)
        assertEquals("releases", start.toolProvider)
        assertEquals(listOf("seed"), start.stashes)
        assertEquals(listOf("apiToken"), start.sensitiveParameters)
    }

    @Test
    fun `the names at their bound decode and one past it is refused`() {
        val scriptAtBound = startOf(
            ServiceCodec.decode(startLine(""""script":"${"s".repeat(256)}"""")),
        )
        assertEquals(256, scriptAtBound.script.length)
        val keyAtBound = startOf(
            ServiceCodec.decode(
                startLine(""""script":"a.kts","idempotencyKey":"${"k".repeat(128)}""""),
            ),
        )
        assertEquals(128, keyAtBound.idempotencyKey?.length)
        val workspaceAtBound = startOf(
            ServiceCodec.decode(
                startLine(""""script":"a.kts","workspace":"${"w".repeat(256)}""""),
            ),
        )
        assertEquals(256, workspaceAtBound.workspace?.length)

        listOf(
            """"script":"${"s".repeat(257)}"""",
            """"script":"a.kts","workspace":"${"w".repeat(257)}"""",
            """"script":"a.kts","idempotencyKey":"${"k".repeat(129)}"""",
            """"script":""""",
            """"script":"a.kts","workspace":""""",
            """"script":"a.kts","idempotencyKey":""""",
        ).forEach { fields ->
            assertMalformed(ServiceCodec.decode(startLine(fields)))
        }
    }

    @Test
    fun `a field of the wrong shape is refused as malformed whatever it holds`() {
        listOf(
            """"script":"a.kts","configuration":"fast"""",
            """"script":"a.kts","configuration":{"nested":{"x":1}}""",
            """"script":"a.kts","parameters":5""",
            """"script":"a.kts","parameters":{"target":{"x":1}}""",
            """"script":"a.kts","parameterContract":{"name":"target"}""",
            """"script":"a.kts","sensitiveParameters":"apiToken"""",
            """"script":"a.kts","sensitiveParameters":[""]""",
            """"script":"a.kts","sensitiveParameters":[7]""",
            """"script":"a.kts","stashes":"seed"""",
            """"script":"a.kts","stashes":[7]""",
            """"script":"a.kts","credentialProvider":""""",
            """"script":"a.kts","credentialProvider":7""",
            """"script":"a.kts","toolProvider":7""",
            """"script":"a.kts","configurationProvider":{"provider":"vault"}""",
            """"script":"a.kts","configurationProvider":{"keys":["db"]}""",
        ).forEach { fields ->
            assertMalformed(ServiceCodec.decode(startLine(fields)))
        }
    }

    @Test
    fun `a description line decodes with its script and refuses one without`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"describe.parameters","script":"build.kts"}""",
        )
        val describe = assertInstanceOf(
            ServiceRequest.DescribeParameters::class.java,
            assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request,
        )
        assertEquals("build.kts", describe.script)

        assertMalformed(
            ServiceCodec.decode(
                """{"schema":"pipelinek.service/2","op":"describe.parameters"}""",
            ),
        )
        assertMalformed(
            ServiceCodec.decode(describeLine(""""script":"${"s".repeat(257)}"""")),
        )
    }

    @Test
    fun `a sensitive value has no textual representation in the request`() {
        val secret = "s3cr3t-value-9"
        val configSecret = "cfg-secret-9"
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = "key-9",
            configuration = mapOf("dbPass" to configSecret),
            parameters = mapOf("apiToken" to secret),
        ).withSensitiveParameters(listOf("apiToken"))

        val published = request.toString()

        assertFalse(published.contains(secret), "the sensitive value never travels in a diagnostic")
        assertFalse(published.contains(configSecret), "a configuration value never travels either")
        assertTrue(published.contains("sensitiveParameters=1 names"), "only the count of names is printed")

        val decoded = startOf(ServiceCodec.decode(ServiceCodec.encode(request)))
        assertFalse(decoded.toString().contains(secret), "the read-back request hides it the same way")
        assertEquals(listOf("apiToken"), decoded.sensitiveParameters)
    }

    @Test
    fun `the idempotency key survives the trip through the wire byte for byte`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = "scratch",
            idempotencyKey = "req-00042-stable",
            configuration = mapOf("mode" to "fast"),
            parameters = mapOf("target" to "staging"),
        ).withSensitiveParameters(listOf("apiToken"))

        val line = ServiceCodec.encode(request)
        val decoded = startOf(ServiceCodec.decode(line))

        assertEquals("req-00042-stable", decoded.idempotencyKey)
        assertEquals(request, decoded)
        assertEquals(request.hashCode(), decoded.hashCode())
        assertEquals(line, ServiceCodec.encode(decoded), "a second trip writes the very same line")

        val keyless = ServiceRequest.StartRun(ServiceProtocol.SCHEMA, "build.kts", null, null)
        val readBack = startOf(ServiceCodec.decode(ServiceCodec.encode(keyless)))
        assertNull(readBack.idempotencyKey, "an absent key reads back absent, not empty")
        assertEquals(keyless, readBack)
    }

    private fun startLine(fields: String): String =
        """{"schema":"pipelinek.service/2","op":"run.start",""" + fields + "}"

    private fun describeLine(fields: String): String =
        """{"schema":"pipelinek.service/2","op":"describe.parameters",""" + fields + "}"

    private fun startOf(decoding: ServiceDecoding): ServiceRequest.StartRun =
        assertInstanceOf(
            ServiceRequest.StartRun::class.java,
            assertInstanceOf(ServiceDecoding.Decoded::class.java, decoding).request,
        )

    private fun assertMalformed(decoding: ServiceDecoding) {
        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoding)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }
}
