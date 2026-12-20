package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterConstraints
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterFormat
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The parameters of a run, on the wire.
 *
 * ## The guarantee under trial
 *
 * That the values a client delivers and the declaration it knows travel together, that a
 * line which carries a shape the protocol does not admit is a malformed line, and that the
 * refusal about the parameters comes back with its name.
 *
 * ## Why the DECLARATION travels
 *
 * Because the service never compiles a script to learn what it declares: compiling it would
 * run the author's code inside the service. The declaration comes from the manifest an
 * operator approved for the script, a description hands it to the client, and the client
 * hands it back with the start, so the service checks the values against DATA. The
 * authority is still the declaration of the script: the child verifies the values against
 * it before the body runs.
 *
 * A declaration with a blank name, type or choice is a shape no parameter of the domain can
 * carry, so the line that carries one is malformed, and never an exception.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ServiceParametersProtocolTest {

    @Test
    fun `a request to start a run carries the parameters it was given`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameters":{"target":"prod","dryRun":"false"}}""",
        )

        val request = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, request)
        assertEquals(
            mapOf("target" to "prod", "dryRun" to "false"),
            start.parameters,
            "the values travel with the request",
        )
    }

    @Test
    fun `a request without parameters carries none`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts"}""",
        )

        val request = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, request)
        assertEquals(emptyMap<String, String>(), start.parameters)
        assertTrue(start.parameterContract.isEmpty())
    }

    @Test
    fun `the declaration of the parameters travels with the values`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameters":{"target":"prod"},""" +
                """"parameterContract":[{"name":"target","type":"string","defaultValue":"staging"},""" +
                """{"name":"mode","type":"choice","choices":["fast","safe"]}]}""",
        )

        val request = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, request)
        assertEquals(2, start.parameterContract.size)
        assertEquals("target", start.parameterContract[0].name)
        assertEquals("string", start.parameterContract[0].type)
        assertEquals(ParameterDefault.Text("staging"), start.parameterContract[0].defaultValue)
        assertEquals(false, start.parameterContract[0].required, "a default was optional in the first version")
        assertEquals("mode", start.parameterContract[1].name)
        assertEquals("choice", start.parameterContract[1].type)
        assertEquals(listOf("fast", "safe"), start.parameterContract[1].choices)
        assertEquals(true, start.parameterContract[1].required, "no default was required in the first version")
    }

    @Test
    fun `a request that carries the parameters and the declaration is encoded back the same`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            configuration = emptyMap(),
            parameters = mapOf("target" to "prod"),
            parameterContract = listOf(
                ParameterSpec("target", "string", ParameterDefault.Text("staging"), required = false),
            ),
        )

        val decoded = ServiceCodec.decode(ServiceCodec.encode(request))
        val decodedRequest = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, decodedRequest)
        assertEquals(mapOf("target" to "prod"), start.parameters)
        assertEquals("target", start.parameterContract.single().name)
        assertEquals(ParameterDefault.Text("staging"), start.parameterContract.single().defaultValue)
        assertEquals(false, start.parameterContract.single().required)
    }

    @Test
    fun `the first version of the wire is read as the declaration it names`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameterContract":[{"name":"target","type":"string","defaultValue":"staging"},""" +
                """{"name":"dryRun","type":"boolean","defaultValue":"false"},""" +
                """{"name":"mode","type":"choice","choices":["fast","safe"]}]}""",
        )

        val start = assertInstanceOf(
            ServiceRequest.StartRun::class.java,
            assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request,
        )
        assertEquals(false, start.parameterContract[0].required)
        assertEquals(ParameterDefault.Flag(false), start.parameterContract[1].defaultValue)
        assertEquals(false, start.parameterContract[1].required)
        assertEquals(true, start.parameterContract[2].required)
    }

    @Test
    fun `a typed boolean is read as the flag it is and never as the text of it`() {
        val typed = listOf(
            """{"name":"dryRun","type":"boolean","defaultValue":false}""",
            """{"name":"enabled","type":"string","defaultValue":true}""",
        )
        val accepted = ParameterContractCodec.decodeParameterContract(
            kotlinx.serialization.json.Json.parseToJsonElement("[${typed[0]}]"),
        )
        assertEquals(ParameterDefault.Flag(false), accepted?.single()?.defaultValue)

        val refused = assertInstanceOf(
            ServiceDecoding.Refused::class.java,
            ServiceCodec.decode(
                """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                    """"parameterContract":[${typed[1]}]}""",
            ),
        )
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `an obligation has to be a JSON boolean and a field the shape does not name is malformed`() {
        for (entry in listOf(
            """{"name":"target","type":"string","required":"true"}""",
            """{"name":"target","type":"string","required":1}""",
            """{"name":"target","type":"string","secret":"x"}""",
        )) {
            val decoded = ServiceCodec.decode(
                """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                    """"parameterContract":[$entry]}""",
            )
            val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded, "the entry $entry")
            assertEquals(ServiceRefusal.MalformedRequest, refused.refusal, "the entry $entry")
        }
    }

    @Test
    fun `a declaration the first shape can state is encoded in the first shape`() {
        val encoded = ServiceCodec.encodeParameterContract(
            listOf(
                ParameterSpec("target", "string", ParameterDefault.Text("staging"), required = false),
                ParameterSpec("dryRun", "boolean"),
            ),
        ).jsonArray.map { it.jsonObject }

        assertEquals(setOf("name", "type", "defaultValue"), encoded[0].keys)
        assertEquals(JsonPrimitive("staging"), encoded[0]["defaultValue"])
        assertEquals(setOf("name", "type"), encoded[1].keys)
    }

    @Test
    fun `the obligation and the description travel when the first shape cannot state them`() {
        val contract = listOf(
            ParameterSpec("mode", "string", ParameterDefault.Text("fast"), required = true, description = "which mode"),
            ParameterSpec("token", "string", required = false),
            ParameterSpec("dryRun", "boolean", ParameterDefault.Flag(true), required = false),
            ParameterSpec("publish", "boolean", ParameterDefault.Flag(false)),
        )
        val encoded = ServiceCodec.encodeParameterContract(contract).jsonArray.map { it.jsonObject }

        assertEquals(JsonPrimitive(true), encoded[0]["required"])
        assertEquals(JsonPrimitive("which mode"), encoded[0]["description"])
        assertEquals(JsonPrimitive(false), encoded[1]["required"])
        assertEquals(JsonPrimitive("true"), encoded[2]["defaultValue"])
        assertEquals(null, encoded[2]["required"], "the first shape derives this obligation")
        assertEquals(JsonPrimitive("false"), encoded[3]["defaultValue"])
        assertEquals(JsonPrimitive(true), encoded[3]["required"])
        assertEquals(contract, ParameterContractCodec.decodeParameterContract(ServiceCodec.encodeParameterContract(contract)))
    }

    @Test
    fun `a request declares its sensitive parameters by name and they come back`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameters":{"apiToken":"s3cr3t-value"},"sensitiveParameters":["apiToken"]}""",
        )

        val request = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, request)
        assertEquals(listOf("apiToken"), start.sensitiveParameters)
    }

    @Test
    fun `a request that declares nothing sensitive carries no key and reads as none`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
        )
        assertFalse(
            ServiceCodec.encode(request).contains("sensitiveParameters"),
            "an empty declaration is the wire of today, byte for byte",
        )

        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts"}""",
        )
        val decodedRequest = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, decodedRequest)
        assertEquals(emptyList<String>(), start.sensitiveParameters)
    }

    @Test
    fun `the sensitive names a request carries are encoded back the same`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            parameters = mapOf("apiToken" to "s3cr3t-value"),
        ).withSensitiveParameters(listOf("apiToken"))

        val decoded = ServiceCodec.decode(ServiceCodec.encode(request))
        val decodedRequest = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, decodedRequest)
        assertEquals(listOf("apiToken"), start.sensitiveParameters)
    }

    @Test
    fun `a copy of a request carries its sensitive declaration whole`() {
        // The copy a consumer compiled against the previous release derives
        // from the eleven-parameter shape: if it dropped the declaration, a
        // derived start would persist in clear the values the original
        // protected, and nothing would say so.
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            parameters = mapOf("apiToken" to "s3cr3t-value"),
        ).withSensitiveParameters(listOf("apiToken"))

        val derived = request.copy(script = "other.kts")

        assertEquals("other.kts", derived.script)
        assertEquals(listOf("apiToken"), derived.sensitiveParameters)
        assertEquals(request, request.copy())
    }

    @Test
    fun `a declaration is part of what a request is and deriving one does not mutate the original`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            parameters = mapOf("apiToken" to "s3cr3t-value"),
        )
        val protected = request.withSensitiveParameters(listOf("apiToken"))

        assertEquals(emptyList<String>(), request.sensitiveParameters)
        assertNotEquals(request, protected)
        assertEquals(protected.hashCode(), protected.copy().hashCode())
        assertFalse(
            ServiceCodec.encode(request).contains("sensitiveParameters"),
            "the original keeps the wire of today",
        )
    }

    @Test
    fun `a sensitive field that is not an array is a malformed line`() {
        // A declaration that cannot be read as names protects nothing, and a start that
        // proceeded under it would persist in clear what the client came to protect.
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"sensitiveParameters":"apiToken"}""",
        )

        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `a sensitive field with a name that is not a text is a malformed line`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"sensitiveParameters":[""]}""",
        )

        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `a parameters field that is not an object is a malformed line`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameters":5}""",
        )

        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `a declaration that is not an array is a malformed line`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameterContract":{"name":"target"}}""",
        )

        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `a declaration whose type is not a primitive is a malformed line`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameterContract":[{"name":"target","type":{"kind":"string"}}]}""",
        )

        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `a declaration whose type is a number is read as the text of that number`() {
        // The house reading of a primitive: a number is the text of that number. Whether
        // the type is one the product knows is a RULE, and the rule belongs to the service,
        // which refuses it by name.
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                """"parameterContract":[{"name":"target","type":5}]}""",
        )

        val request = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val start = assertInstanceOf(ServiceRequest.StartRun::class.java, request)
        assertEquals("5", start.parameterContract.single().type)
    }

    @Test
    fun `the published request does not print the values of the parameters`() {
        val request = ServiceRequest.StartRun(
            schema = ServiceProtocol.SCHEMA,
            script = "build.kts",
            workspace = null,
            idempotencyKey = null,
            configuration = emptyMap(),
            parameters = mapOf("target" to "prod"),
            parameterContract = emptyList(),
        )

        val published = request.toString()

        assertFalse(published.contains("prod"), "the values do not travel in a diagnostic")
        assertTrue(published.contains("parameters=1 values"), "the shape of the request does")
    }

    @Test
    fun `the refusal of the parameters comes back with its name and its reason`() {
        val line = ServiceCodec.encode(
            ServiceResponse.Refused(
                ServiceProtocol.SCHEMA,
                ServiceRefusal.ParametersRefused(
                    "the-parameter-has-the-wrong-type",
                    "the value of the parameter 'dryRun' does not fit the type 'boolean'",
                ),
            ),
        )

        val decoded = ServiceCodec.decodeLine(line)
        val refused = assertInstanceOf(ServiceLine.Refused::class.java, decoded)
        val parameters = assertInstanceOf(ServiceRefusal.ParametersRefused::class.java, refused.refusal)
        assertEquals("the-parameter-has-the-wrong-type", parameters.reason)
        assertTrue(parameters.detail.contains("dryRun"))
    }

    @Test
    fun `a request to describe the parameters is read as such`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"describe.parameters","script":"build.kts"}""",
        )

        val request = assertInstanceOf(ServiceDecoding.Decoded::class.java, decoded).request
        val describe = assertInstanceOf(ServiceRequest.DescribeParameters::class.java, request)
        assertEquals("build.kts", describe.script)
    }

    @Test
    fun `a request to describe the parameters without a script is a malformed line`() {
        val decoded = ServiceCodec.decode(
            """{"schema":"pipelinek.service/2","op":"describe.parameters"}""",
        )

        val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded)
        assertEquals(ServiceRefusal.MalformedRequest, refused.refusal)
    }

    @Test
    fun `a declaration with a blank name, type or choice is a malformed line, and not an exception`() {
        for (entry in listOf(
            """{"name":" ","type":"string"}""",
            """{"name":"target","type":""}""",
            """{"name":"mode","type":"choice","choices":["fast",""]}""",
        )) {
            val decoded = ServiceCodec.decode(
                """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                    """"parameterContract":[$entry]}""",
            )

            val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded, "the entry $entry")
            assertEquals(ServiceRefusal.MalformedRequest, refused.refusal, "the entry $entry")
        }
    }

    @Test
    fun `the declarative constraints travel with the declaration and come back whole`() {
        val contract = listOf(
            ParameterSpec(
                name = "service",
                type = "string",
                defaultValue = ParameterDefault.Text("api"),
                required = false,
                constraints = ParameterConstraints(
                    pattern = "^[a-z][a-z0-9-]*\$",
                    minLength = 2,
                    maxLength = 20,
                    minimum = 0,
                    maximum = 99,
                    allowedValues = listOf("api", "web"),
                    format = ParameterFormat.UUID,
                ),
            ),
        )

        val encoded = ServiceCodec.encodeParameterContract(contract).jsonArray.single().jsonObject
        assertEquals(setOf("name", "type", "defaultValue", "constraints"), encoded.keys)
        val constraints = encoded["constraints"]!!.jsonObject
        assertEquals(
            setOf("pattern", "minLength", "maxLength", "minimum", "maximum", "enum", "format"),
            constraints.keys,
        )
        assertEquals(JsonPrimitive("^[a-z][a-z0-9-]*\$"), constraints["pattern"])
        assertEquals(JsonPrimitive(2), constraints["minLength"])
        assertEquals(JsonPrimitive(20), constraints["maxLength"])
        assertEquals(JsonPrimitive(0), constraints["minimum"])
        assertEquals(JsonPrimitive(99), constraints["maximum"])
        assertEquals(JsonPrimitive("uuid"), constraints["format"])
        assertEquals(
            contract,
            ParameterContractCodec.decodeParameterContract(ServiceCodec.encodeParameterContract(contract)),
        )
    }

    @Test
    fun `a declaration without constraints keeps the shape and the digest of the first wire`() {
        val legacy = ParameterSpec(
            name = "target",
            type = "string",
            defaultValue = ParameterDefault.Text("staging"),
            required = false,
        )
        val encoded = ServiceCodec.encodeParameterContract(listOf(legacy)).jsonArray.single().jsonObject
        assertFalse(encoded.containsKey("constraints"), "the empty constraints were written: $encoded")
        assertEquals(
            listOf(legacy),
            ParameterContractCodec.decodeParameterContract(ServiceCodec.encodeParameterContract(listOf(legacy))),
        )

        val constrained = legacy.copy(constraints = ParameterConstraints(pattern = "[a-z]+"))
        assertNotEquals(
            ServiceCodec.parameterContractDigest(listOf(legacy)),
            ServiceCodec.parameterContractDigest(listOf(constrained)),
        )
        assertEquals(
            listOf(constrained),
            ParameterContractCodec.decodeParameterContract(ServiceCodec.encodeParameterContract(listOf(constrained))),
            "a constraints object without the format field is a declaration this build reads",
        )
    }

    @Test
    fun `a constraints object outside the closed shape is a malformed line`() {
        for (entry in listOf(
            """{"name":"target","type":"string","constraints":"strict"}""",
            """{"name":"target","type":"string","constraints":[]}""",
            """{"name":"target","type":"string","constraints":{"secret":"x"}}""",
            """{"name":"target","type":"string","constraints":{"minLength":"3"}}""",
            """{"name":"target","type":"string","constraints":{"minimum":1.5}}""",
            """{"name":"target","type":"string","constraints":{"pattern":{"x":1}}}""",
            """{"name":"target","type":"string","constraints":{"enum":[{"x":1}]}}""",
            """{"name":"target","type":"string","constraints":{"format":"uri"}}""",
        )) {
            val decoded = ServiceCodec.decode(
                """{"schema":"pipelinek.service/2","op":"run.start","script":"build.kts",""" +
                    """"parameterContract":[$entry]}""",
            )
            val refused = assertInstanceOf(ServiceDecoding.Refused::class.java, decoded, "the entry $entry")
            assertEquals(ServiceRefusal.MalformedRequest, refused.refusal, "the entry $entry")
        }
    }

    @Test
    fun `the refusal of a description has a name of its own`() {
        // The refusal of a DESCRIPTION is not the refusal of the VALUES: the
        // values are fixed and sent again, and a description the service
        // cannot produce is asked of the operator, who approves a manifest.
        // One word for both would make the client read the reason to tell
        // them apart.
        val line = ServiceCodec.encode(
            ServiceResponse.Refused(
                ServiceProtocol.SCHEMA,
                ServiceRefusal.DescribeParametersRefused(
                    "the-script-has-no-approved-manifest",
                    "there is no approved manifest 'build.kts.parameters.json' next to the script",
                ),
            ),
        )

        val decoded = ServiceCodec.decodeLine(line)
        val refused = assertInstanceOf(ServiceLine.Refused::class.java, decoded)
        val description = assertInstanceOf(
            ServiceRefusal.DescribeParametersRefused::class.java,
            refused.refusal,
        )
        assertEquals("the-script-has-no-approved-manifest", description.reason)
        assertTrue(description.detail.contains("build.kts.parameters.json"), "the detail travels whole")
    }
}
