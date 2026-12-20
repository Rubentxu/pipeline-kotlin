package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The wire of a tool provider session, and the typed client that speaks it.
 *
 * ## The guarantee under trial
 *
 * That every operation of a tool provider session is a NAMED request with NAMED bounds, that a
 * line which breaks a bound is refused as malformed before any rule of the service is asked,
 * that a denial travels in the closed words of [ServiceToolDenial] and carries no detail of the
 * backend that was asked, and that the client turns an answer into a typed fact or into a named
 * negative —in particular, that a start answered without the echo of the tool provider it
 * named is [ServiceAnswer.Unreadable], never a silent success under the local installations.
 *
 * ## The capacity this serves
 *
 * A controller that holds the releases of a run answers the tool a `withTools` scope asks for,
 * when it asks, with four calls: register, poll, answer and close. It must be able to tell a
 * service that does not serve tool sessions from one that merely refused its session, without
 * reading prose.
 *
 * ## Why this instrument
 *
 * The codec is a pure function of a line and the client talks to a faked channel: no socket, no
 * store and no clock. Whether the service honours the rules is proved against the real service.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ServiceToolProviderProtocolTest {

    private val descriptor = ServiceToolDescriptor(
        name = "probe",
        version = "1",
        digest = "sha256:probe-1",
        root = "/opt/tools/probe/1",
        binDirectories = listOf("/opt/tools/probe/1/bin"),
        exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
    )

    private val descriptorLine =
        """{"name":"probe","version":"1","digest":"sha256:probe-1","root":"/opt/tools/probe/1",""" +
            """"binDirectories":["/opt/tools/probe/1/bin"],"exports":{"PROBE_HOME":"/opt/tools/probe/1"}}"""

    @Test
    fun `a registration decodes with the name of the provider and nothing else`() {
        assertEquals(
            ServiceRequest.ToolRegister(ServiceProtocol.SCHEMA, "tools"),
            decoded("""{"schema":"pipelinek.service/2","op":"tool.provider.register","provider":"tools","auth":"token-1"}"""),
        )
    }

    @Test
    fun `a registration whose name is missing, empty or over the bound is refused as malformed`() {
        val malformed = listOf(
            """{"schema":"pipelinek.service/2","op":"tool.provider.register"}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.register","provider":""}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.register","provider":null}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.register",""" +
                """"provider":"${"p".repeat(ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH + 1)}"}""",
        )

        malformed.forEach { line ->
            assertEquals(
                ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                ServiceCodec.decode(line),
                "this line is not a registration: $line",
            )
        }
    }

    @Test
    fun `a poll decodes with its wait and a poll without a wait does not wait`() {
        assertEquals(
            ServiceRequest.ToolPoll(ServiceProtocol.SCHEMA, "session-1", 750L),
            decoded(
                """{"schema":"pipelinek.service/2","op":"tool.provider.poll","sessionId":"session-1","waitMillis":750}""",
            ),
        )
        assertEquals(
            ServiceRequest.ToolPoll(ServiceProtocol.SCHEMA, "session-1", 0L),
            decoded("""{"schema":"pipelinek.service/2","op":"tool.provider.poll","sessionId":"session-1"}"""),
            "an absent wait is a poll that does not wait, and not a poll that waits for ever",
        )
        listOf("-1", "${ServiceProtocol.MAX_PROVIDER_POLL_WAIT_MILLIS + 1}", "\"soon\"").forEach { wait ->
            assertEquals(
                ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                ServiceCodec.decode(
                    """{"schema":"pipelinek.service/2","op":"tool.provider.poll","sessionId":"session-1","waitMillis":$wait}""",
                ),
                "a wait of $wait is not a wait the protocol allows",
            )
        }
    }

    @Test
    fun `a grant decodes with its revision and its descriptor`() {
        val granted = decoded(
            """{"schema":"pipelinek.service/2","op":"tool.provider.answer","sessionId":"session-1",""" +
                """"requestId":"request-1","decision":"grant","revision":"rev-7","descriptor":$descriptorLine}""",
        ) as ServiceRequest.ToolAnswer

        assertEquals(ServiceRequest.ToolAnswer(ServiceProtocol.SCHEMA, "session-1", "request-1", true, "rev-7", descriptor, null), granted)
    }

    @Test
    fun `a denial decodes in each of its closed words`() {
        val head = """{"schema":"pipelinek.service/2","op":"tool.provider.answer","sessionId":"s","requestId":"q","decision":"deny","""
        val cases = mapOf(
            "$head\"denial\":{\"reason\":\"not-installed\"}}" to ServiceToolDenial.NotInstalled,
            "$head\"denial\":{\"reason\":\"invalid-descriptor\"}}" to ServiceToolDenial.InvalidDescriptor,
            "$head\"denial\":{\"reason\":\"version-mismatch\",\"installedVersion\":\"2\"}}" to
                ServiceToolDenial.VersionMismatch("2"),
            "$head\"denial\":{\"reason\":\"digest-mismatch\",\"actualDigest\":\"sha256:other\"}}" to
                ServiceToolDenial.DigestMismatch("sha256:other"),
            "$head\"denial\":{\"reason\":\"unavailable\",\"unavailableReason\":\"provider-gone\"}}" to
                ServiceToolDenial.Unavailable("provider-gone"),
        )

        cases.forEach { (line, denial) ->
            val answer = decoded(line) as ServiceRequest.ToolAnswer
            assertFalse(answer.granted, line)
            assertEquals(denial, answer.denial, line)
        }
    }

    @Test
    fun `an answer whose shape is wrong is refused as malformed`() {
        val head = """{"schema":"pipelinek.service/2","op":"tool.provider.answer","sessionId":"s","requestId":"q","""
        val malformed = listOf(
            "$head\"decision\":\"maybe\"}",
            "$head\"decision\":\"grant\"}",
            "$head\"decision\":\"grant\",\"descriptor\":$descriptorLine}",
            "$head\"decision\":\"grant\",\"revision\":\"rev-1\"}",
            "$head\"decision\":\"grant\",\"revision\":\"rev-1\",\"descriptor\":$descriptorLine,\"denial\":{\"reason\":\"not-installed\"}}",
            "$head\"decision\":\"deny\"}",
            "$head\"decision\":\"deny\",\"revision\":\"rev-1\",\"denial\":{\"reason\":\"not-installed\"}}",
            "$head\"decision\":\"deny\",\"descriptor\":$descriptorLine,\"denial\":{\"reason\":\"not-installed\"}}",
            "$head\"decision\":\"deny\",\"denial\":{\"reason\":\"no-such-case\"}}",
            "$head\"decision\":\"deny\",\"denial\":{\"reason\":\"version-mismatch\"}}",
            "$head\"decision\":\"deny\",\"denial\":{\"reason\":\"digest-mismatch\"}}",
            "$head\"decision\":\"deny\",\"denial\":{\"reason\":\"unavailable\"}}",
            "$head\"decision\":\"deny\",\"denial\":{\"reason\":\"unavailable\",\"unavailableReason\":\"the backend exploded at noon\"}}",
            "$head\"decision\":\"grant\",\"revision\":\"rev-1\",\"descriptor\":{\"name\":\"probe\"}}",
            "$head\"decision\":\"grant\",\"revision\":\"rev-1\"," +
                "\"descriptor\":{\"name\":\"probe\",\"version\":\"1\",\"digest\":\"d\",\"root\":\"/r\"," +
                "\"binDirectories\":\"/r/bin\",\"exports\":{}}}",
            "$head\"decision\":\"grant\",\"revision\":\"rev-1\"," +
                "\"descriptor\":{\"name\":\"probe\",\"version\":\"1\",\"digest\":\"d\",\"root\":\"/r\"," +
                "\"binDirectories\":[\"/r/bin\"],\"exports\":{\"P\":7}}}",
        )

        malformed.forEach { line ->
            assertEquals(
                ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                ServiceCodec.decode(line),
                "this line is not an answer: ${line.take(180)}",
            )
        }
    }

    @Test
    fun `a renewal decodes with its request and its extension, and without one asks for the default slice`() {
        assertEquals(
            ServiceRequest.ToolRenew(ServiceProtocol.SCHEMA, "session-1", "request-1", 750L),
            decoded(
                """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1",""" +
                    """"requestId":"request-1","extendMillis":750}""",
            ),
        )
        assertEquals(
            ServiceRequest.ToolRenew(ServiceProtocol.SCHEMA, "session-1", "request-1", 0L),
            decoded(
                """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1",""" +
                    """"requestId":"request-1"}""",
            ),
            "an absent extension is the slice the service grants by default",
        )
        listOf(
            """{"schema":"pipelinek.service/2","op":"tool.provider.renew","requestId":"request-1"}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1"}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1","requestId":"request-1","extendMillis":0}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1","requestId":"request-1","extendMillis":-1}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1",""" +
                """"requestId":"request-1","extendMillis":${ServiceProtocol.MAX_PROVIDER_RENEW_MILLIS + 1}}""",
            """{"schema":"pipelinek.service/2","op":"tool.provider.renew","sessionId":"session-1","requestId":"request-1","extendMillis":"soon"}""",
        ).forEach { line ->
            assertEquals(
                ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                ServiceCodec.decode(line),
                "this line is not a renewal: $line",
            )
        }
    }

    @Test
    fun `a close decodes with the one name it needs`() {
        assertEquals(
            ServiceRequest.ToolClose(ServiceProtocol.SCHEMA, "session-1"),
            decoded("""{"schema":"pipelinek.service/2","op":"tool.provider.close","sessionId":"session-1"}"""),
        )
        assertEquals(
            ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
            ServiceCodec.decode("""{"schema":"pipelinek.service/2","op":"tool.provider.close"}"""),
        )
    }

    @Test
    fun `a start names the tool provider as a plain name and one that names it badly is refused`() {
        val named = decoded(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts","toolProvider":"tools"}""",
        ) as ServiceRequest.StartRun

        assertEquals("tools", named.toolProvider)
        assertEquals(
            null,
            (decoded("""{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts"}""")
                as ServiceRequest.StartRun).toolProvider,
            "a start that names no provider resolves its tools from this machine, as it always did",
        )
        listOf(
            "\"toolProvider\":\"\"",
            "\"toolProvider\":7",
            "\"toolProvider\":null",
            "\"toolProvider\":{\"provider\":\"tools\"}",
            "\"toolProvider\":[\"tools\"]",
            "\"toolProvider\":\"${"p".repeat(ServiceProtocol.MAX_PROVIDER_FIELD_LENGTH + 1)}\"",
        ).forEach { field ->
            assertEquals(
                ServiceDecoding.Refused(ServiceRefusal.MalformedRequest),
                ServiceCodec.decode("""{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",$field}"""),
                "a tool provider that is not a name is refused as malformed: ${field.take(80)}",
            )
        }
    }

    @Test
    fun `every request of a tool provider session survives the trip through the wire`() {
        val requests = listOf(
            ServiceRequest.ToolRegister(ServiceProtocol.SCHEMA, "tools"),
            ServiceRequest.ToolPoll(ServiceProtocol.SCHEMA, "session-1", 250L),
            ServiceRequest.ToolAnswer(ServiceProtocol.SCHEMA, "session-1", "request-1", true, "rev-7", descriptor, null),
            ServiceRequest.ToolAnswer(
                ServiceProtocol.SCHEMA, "session-1", "request-1", false, null, null,
                ServiceToolDenial.VersionMismatch("2"),
            ),
            ServiceRequest.ToolRenew(ServiceProtocol.SCHEMA, "session-1", "request-1", 250L),
            ServiceRequest.ToolRenew(ServiceProtocol.SCHEMA, "session-1", "request-1", 0L),
            ServiceRequest.ToolClose(ServiceProtocol.SCHEMA, "session-1"),
            ServiceRequest.StartRun(
                schema = ServiceProtocol.SCHEMA,
                script = "build.kts",
                workspace = null,
                idempotencyKey = null,
                toolProvider = "tools",
            ),
        )

        requests.forEach { request ->
            val line = ServiceCodec.encode(request, "token-1")
            val back = assertInstanceOf(ServiceDecoding.Decoded::class.java, ServiceCodec.decode(line))
            assertEquals(request, back.request, "what the client wrote is what the service reads: ${line.take(200)}")
            assertEquals("token-1", back.credential, "the credential travels with every operation")
        }
    }

    @Test
    fun `the answer that carries a descriptor never renders its paths`() {
        val text = ServiceRequest.ToolAnswer(
            ServiceProtocol.SCHEMA, "session-1", "request-1", true, "rev-7", descriptor, null,
        ).toString()

        assertFalse(text.contains("/opt/tools"), "a diagnostic is not where an installation belongs: $text")
        assertTrue(
            text.contains("session-1") && text.contains("request-1") && text.contains("grant"),
            "the identity and decision of the answer are shown: $text",
        )
    }

    @Test
    fun `the refusal of a tool provider request comes back with its name and its reason`() {
        val refused = ServiceCodec.decodeLine(
            """{"schema":"pipelinek.service/2","kind":"refused",""" +
                """"refusal":{"kind":"tool-provider-refused","reason":"tool-sessions-not-composed","detail":"d"}}""",
        )
        val line = assertInstanceOf(ServiceLine.Refused::class.java, refused)
        assertEquals(
            ServiceRefusal.ToolProviderRefused("tool-sessions-not-composed", "d"),
            line.refusal,
        )
        assertEquals("tool-provider-refused", line.refusal.kind)

        val refusal = ServiceRefusal.ToolProviderRefused("request-unknown", "no request waits")
        val back = assertInstanceOf(
            ServiceLine.Refused::class.java,
            ServiceCodec.decodeLine(ServiceCodec.encode(ServiceResponse.Refused(ServiceProtocol.SCHEMA, refusal))),
        )
        assertEquals(refusal, back.refusal)
        assertEquals(
            null,
            ServiceCodec.decodeLine(
                """{"schema":"pipelinek.service/2","kind":"refused","refusal":{"kind":"tool-provider-refused","reason":"r"}}""",
            ),
            "a refusal without its facts is not read",
        )
    }

    @Test
    fun `the client registers a provider and reads the session it was given`() {
        val channel = FakeChannel(answered("""{"sessionId":"session-1","leaseMillis":15000}"""))

        val answer = client(channel).registerToolProvider("tools")

        assertEquals(
            ServiceProviderSession("session-1", 15000L),
            assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value,
        )
        assertTrue(channel.written.single().contains("\"op\":\"tool.provider.register\""))
    }

    @Test
    fun `the client tells an idle poll from an acquisition and from a release`() {
        val idle = client(FakeChannel(answered("""{"state":"idle"}"""))).pollToolProvider("session-1", 100L)
        val asked = client(
            FakeChannel(
                answered(
                    """{"state":"asked","requestId":"request-1","correlationId":"corr-1","attempt":3,""" +
                        """"idempotencyKey":"key-9","requirement":{"name":"probe","version":"1","digest":"sha256:probe-1"}}""",
                ),
            ),
        ).pollToolProvider("session-1", 100L)
        val released = client(
            FakeChannel(
                answered(
                    """{"state":"released","idempotencyKey":"key-9","correlationId":"corr-1",""" +
                        """"name":"probe","version":"1"}""",
                ),
            ),
        ).pollToolProvider("session-1", 100L)

        assertEquals(ServiceToolPoll.Idle, assertInstanceOf(ServiceAnswer.Answered::class.java, idle).value)
        assertEquals(
            ServiceToolPoll.Acquire(
                "request-1", "corr-1", 3L, "key-9",
                ToolRequirement("probe", "1", Digest("sha256:probe-1")),
            ),
            assertInstanceOf(ServiceAnswer.Answered::class.java, asked).value,
        )
        assertEquals(
            ServiceToolPoll.Release("key-9", "corr-1", "probe", "1"),
            assertInstanceOf(ServiceAnswer.Answered::class.java, released).value,
        )
    }

    @Test
    fun `a poll answered with a budget hands it to the acquisition and one answered without carries none`() {
        val withBudget = client(
            FakeChannel(
                answered(
                    """{"state":"asked","requestId":"request-1","correlationId":"corr-1","attempt":3,""" +
                        """"acquisitionOrdinal":3,"budgetMillis":12345,"totalBudgetMillis":67890,""" +
                        """"idempotencyKey":"key-9","requirement":{"name":"probe","version":"1","digest":"sha256:probe-1"}}""",
                ),
            ),
        ).pollToolProvider("session-1", 100L)
        val withoutBudget = client(
            FakeChannel(
                answered(
                    """{"state":"asked","requestId":"request-1","correlationId":"corr-1","attempt":3,""" +
                        """"idempotencyKey":"key-9","requirement":{"name":"probe","version":"1","digest":"sha256:probe-1"}}""",
                ),
            ),
        ).pollToolProvider("session-1", 100L)

        val budgeted = assertInstanceOf(
            ServiceToolPoll.Acquire::class.java,
            assertInstanceOf(ServiceAnswer.Answered::class.java, withBudget).value,
        )
        assertEquals(3L, budgeted.attempt)
        assertEquals(3L, budgeted.acquisitionOrdinal, "the ordinal under the name that says what it counts")
        assertEquals(12345L, budgeted.budgetMillis)
        assertEquals(67890L, budgeted.totalBudgetMillis)
        assertEquals(
            ServiceToolPoll.Acquire(
                "request-1", "corr-1", 3L, "key-9",
                ToolRequirement("probe", "1", Digest("sha256:probe-1")),
            ),
            budgeted,
            "the five facts a poll without a budget has always had still say what the ask is",
        )

        val plain = assertInstanceOf(
            ServiceToolPoll.Acquire::class.java,
            assertInstanceOf(ServiceAnswer.Answered::class.java, withoutBudget).value,
        )
        assertEquals(3L, plain.acquisitionOrdinal)
        assertEquals(null, plain.budgetMillis, "a service that communicates no budget leaves none to read")
        assertEquals(null, plain.totalBudgetMillis)
    }

    @Test
    fun `a poll answered in a shape nobody asked for is not a success`() {
        listOf(
            """{"state":"asked","requestId":"r","correlationId":"c","attempt":1,"idempotencyKey":"k"}""",
            """{"state":"asked","requestId":"r","correlationId":"c","attempt":1,"idempotencyKey":"k","requirement":{"name":"probe"}}""",
            """{"state":"asked","requestId":"r","correlationId":"c","idempotencyKey":"k","requirement":{"name":"probe","version":"1"}}""",
            """{"state":"released","idempotencyKey":"k","correlationId":"c","name":"probe"}""",
            """{"state":"asked","requestId":"r","correlationId":"c","attempt":1,"acquisitionOrdinal":2,""" +
                """"idempotencyKey":"k","requirement":{"name":"probe","version":"1"}}""",
            """{"state":"asked","requestId":"r","correlationId":"c","attempt":1,"budgetMillis":-1,""" +
                """"idempotencyKey":"k","requirement":{"name":"probe","version":"1"}}""",
            """{"state":"asked","requestId":"r","correlationId":"c","attempt":1,"budgetMillis":"soon",""" +
                """"idempotencyKey":"k","requirement":{"name":"probe","version":"1"}}""",
            """{"state":"asked","requestId":"r","correlationId":"c","attempt":1,"totalBudgetMillis":{},""" +
                """"idempotencyKey":"k","requirement":{"name":"probe","version":"1"}}""",
            """{"state":"later"}""",
            "{}",
        ).forEach { result ->
            assertInstanceOf(
                ServiceAnswer.Unreadable::class.java,
                client(FakeChannel(answered(result))).pollToolProvider("session-1", 100L),
                "a poll answered with $result",
            )
        }
    }

    @Test
    fun `the client hands a release over with its revision and reads back the acknowledgement`() {
        val channel = FakeChannel(answered("""{"sessionId":"session-1","outcome":"answered"}"""))
        val materialization = ToolMaterialization(
            release = ToolRelease("probe", "1", Digest("sha256:probe-1")),
            root = "/opt/tools/probe/1",
            binDirectories = listOf("/opt/tools/probe/1/bin"),
            exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
        )

        val answer = client(channel).grantTool("session-1", "request-1", "rev-7", materialization)

        assertEquals(
            ServiceProviderAck("session-1", "answered"),
            assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value,
        )
        val decodedLine = decoded(channel.written.single()) as ServiceRequest.ToolAnswer
        assertEquals("rev-7", decodedLine.revision)
        assertEquals(descriptor, decodedLine.descriptor)
    }

    @Test
    fun `the client denies a tool in the closed words and carries no descriptor`() {
        val channel = FakeChannel(answered("""{"sessionId":"session-1","outcome":"answered"}"""))

        client(channel).denyTool("session-1", "request-1", ServiceToolDenial.NotInstalled)

        val line = channel.written.single()
        assertTrue(line.contains("\"decision\":\"deny\""), line)
        assertTrue(line.contains("\"reason\":\"not-installed\""), line)
        assertFalse(line.contains("descriptor"), "a denial carries no descriptor: $line")
    }

    @Test
    fun `a start answered without the echo of the tool provider it named is not a success`() {
        val withoutEcho = """{"runId":"run-1","correlationId":"corr-1","ownerId":"owner-1","startedAtMs":1700}"""
        val withEcho = """{"runId":"run-1","correlationId":"corr-1","ownerId":"owner-1","startedAtMs":1700,"toolProvider":"tools"}"""

        val missing = client(FakeChannel(answered(withoutEcho))).startRun("build.kts", toolProvider = "tools")
        val echoed = client(FakeChannel(answered(withEcho))).startRun("build.kts", toolProvider = "tools")
        val plain = client(FakeChannel(answered(withoutEcho))).startRun("build.kts")

        assertInstanceOf(
            ServiceAnswer.Unreadable::class.java,
            missing,
            "a service that ignored the field started the run resolving its tools locally",
        )
        assertEquals(
            "tools",
            (assertInstanceOf(ServiceAnswer.Answered::class.java, echoed).value as ServiceRunStart).toolProvider,
        )
        assertEquals(
            null,
            (assertInstanceOf(ServiceAnswer.Answered::class.java, plain).value as ServiceRunStart).toolProvider,
            "a start that names no provider is answered as it always was",
        )
    }

    @Test
    fun `the client renews an acquisition and reads back the budget that remains`() {
        val channel = FakeChannel(
            answered("""{"sessionId":"session-1","outcome":"renewed","budgetMillis":19000,"totalBudgetMillis":899000}"""),
        )

        val answer = client(channel).renewToolAcquire("session-1", "request-1", 20_000L)

        assertEquals(
            ServiceAcquireRenewal("session-1", 19_000L, 899_000L),
            assertInstanceOf(ServiceAnswer.Answered::class.java, answer).value,
        )
        val line = channel.written.single()
        assertTrue(line.contains("\"op\":\"tool.provider.renew\""), line)
        assertTrue(line.contains("\"extendMillis\":20000"), line)
    }

    @Test
    fun `a renewal that asks for no extension writes none and a negative one is not sent`() {
        val channel = FakeChannel(
            answered("""{"sessionId":"session-1","outcome":"renewed","budgetMillis":20000,"totalBudgetMillis":900000}"""),
        )

        client(channel).renewToolAcquire("session-1", "request-1")

        assertFalse(channel.written.single().contains("extendMillis"), channel.written.single())

        val refused = client(FakeChannel(emptyList())).renewToolAcquire("session-1", "request-1", -1L)
        assertInstanceOf(ServiceAnswer.Unreadable::class.java, refused)
    }

    @Test
    fun `a renewal answered in a shape nobody asked for is not a success`() {
        listOf(
            """{"sessionId":"session-1","outcome":"renewed"}""",
            """{"sessionId":"session-1","outcome":"answered","budgetMillis":1,"totalBudgetMillis":2}""",
            """{"outcome":"renewed","budgetMillis":1,"totalBudgetMillis":2}""",
            """{"sessionId":"session-1","outcome":"renewed","budgetMillis":-1,"totalBudgetMillis":2}""",
        ).forEach { result ->
            assertInstanceOf(
                ServiceAnswer.Unreadable::class.java,
                client(FakeChannel(answered(result))).renewToolAcquire("session-1", "request-1", 20_000L),
                "a renewal answered with $result",
            )
        }
    }

    @Test
    fun `a renewal against a service that does not serve it is refused with the missing support named`() {
        val channel = FakeChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"refused","refusal":{"kind":"unknown-op"}}""",
            ),
        )

        val answer = client(channel).renewToolAcquire("session-1", "request-1", 20_000L)

        assertEquals(
            ServiceRefusal.ToolProviderRefused(
                "acquire-budget-not-supported",
                "this service does not serve tool acquire renewals",
            ),
            assertInstanceOf(ServiceAnswer.Refused::class.java, answer).refusal,
            "the combination without support is explained, not discovered at a silent deadline",
        )
    }

    @Test
    fun `the refusal of a tool provider request reaches the client with its name`() {
        val channel = FakeChannel(
            listOf(
                """{"schema":"pipelinek.service/2","kind":"refused",""" +
                    """"refusal":{"kind":"tool-provider-refused",""" +
                    """"reason":"tool-sessions-not-composed","detail":"this service was not started to serve tool sessions"}}""",
            ),
        )

        val answer = client(channel).registerToolProvider("tools")

        assertEquals(
            ServiceRefusal.ToolProviderRefused(
                "tool-sessions-not-composed",
                "this service was not started to serve tool sessions",
            ),
            assertInstanceOf(ServiceAnswer.Refused::class.java, answer).refusal,
            "the missing capability is named, so the client does not confuse it with a refused name",
        )
    }

    private fun decoded(line: String): ServiceRequest =
        assertInstanceOf(ServiceDecoding.Decoded::class.java, ServiceCodec.decode(line)).request

    /** The line of an answer whose result is [result]. */
    private fun answered(result: String): List<String> =
        listOf("""{"schema":"pipelinek.service/2","kind":"answer","result":$result}""")

    private fun client(channel: ServiceChannel): ServiceClient = ServiceClient(
        endpoint = Path.of("/tmp/service.sock"),
        credential = "token-1",
        deadline = null,
        schema = ServiceProtocol.SCHEMA,
        channels = { _, _ -> channel },
    )

    /** A connection that answers with the lines it was given. */
    private class FakeChannel(private val lines: List<String>) : ServiceChannel {

        /** The lines the client wrote. */
        val written = mutableListOf<String>()

        private var index = 0

        override fun write(line: String) {
            written += line
        }

        override fun readLine(): ServiceRead =
            if (index < lines.size) ServiceRead.Line(lines[index++]) else ServiceRead.Closed

        override fun close() = Unit
    }
}
