package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The declaration as a field of a service line, tried against the contract it replaces.
 *
 * The guarantee under trial is that the segregation moves nothing a consumer relies on:
 * a declaration the first version of the wire could state keeps the digest it always
 * had, a line without the field reads as no declaration, a field of the wrong shape is
 * still a malformed line, and an empty contract still writes no key.
 */
class ContractFieldsTest {

    @Test
    fun `the digest of a declaration the first version could state survives the segregation`() {
        assertEquals(HISTORICAL_DIGEST, ServiceCodec.parameterContractDigest(HISTORICAL))
        assertEquals(HISTORICAL_DIGEST, ContractFields.digest(HISTORICAL))
        assertEquals(HISTORICAL_DIGEST, ParameterContractCodec.digest(HISTORICAL))
    }

    @Test
    fun `the boundary digests survive and absence is not the empty text`() {
        assertEquals(EMPTY_DIGEST, ServiceCodec.parameterContractDigest(emptyList()))
        assertEquals(
            EMPTY_TEXT_DIGEST,
            ServiceCodec.parameterContractDigest(
                listOf(ParameterSpec("note", "string", ParameterDefault.Text(""), required = false)),
            ),
        )
        assertEquals(
            ABSENT_DEFAULT_DIGEST,
            ServiceCodec.parameterContractDigest(listOf(ParameterSpec("note", "string"))),
        )
        assertNotEquals(EMPTY_TEXT_DIGEST, ABSENT_DEFAULT_DIGEST)
    }

    @Test
    fun `a first-version line reads as the declaration its digest names`() {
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
        assertEquals(HISTORICAL, start.parameterContract)
        assertEquals(HISTORICAL_DIGEST, ServiceCodec.parameterContractDigest(start.parameterContract))
    }

    @Test
    fun `an absent field is no declaration and a field of the wrong shape is refused`() {
        assertEquals(emptyList<ParameterSpec>(), ContractFields.decodeStartField(buildJsonObject {}))
        assertNull(
            ContractFields.decodeStartField(buildJsonObject { put("parameterContract", Json.parseToJsonElement("5")) }),
        )
        assertNull(
            ContractFields.decodeStartField(
                buildJsonObject { put("parameterContract", Json.parseToJsonElement("""{"name":"target"}""")) },
            ),
        )
        assertEquals(
            HISTORICAL,
            ContractFields.decodeStartField(
                buildJsonObject { put("parameterContract", ContractFields.encode(HISTORICAL)) },
            ),
        )
    }

    @Test
    fun `an empty contract writes no key and a declared one writes the field it always wrote`() {
        val keyless = ServiceRequest.StartRun(ServiceProtocol.SCHEMA, "build.kts", null, null)
        val declared = keyless.copy(parameterContract = HISTORICAL)

        val keylessLine = Json.parseToJsonElement(ServiceCodec.encode(keyless)).jsonObject
        assertTrue("parameterContract" !in keylessLine, "no declaration, no key")

        val declaredLine = Json.parseToJsonElement(ServiceCodec.encode(declared)).jsonObject
        assertEquals(ContractFields.encode(HISTORICAL), declaredLine["parameterContract"])
        assertEquals(
            ServiceCodec.encodeParameterContract(HISTORICAL),
            declaredLine["parameterContract"],
            "the public encoding and the field write the same document",
        )
    }

    @Test
    fun `the field encodes a first-version declaration in the first shape and reads it back`() {
        val encoded = ContractFields.encode(HISTORICAL)
        val first = encoded.first().jsonObject
        assertEquals(setOf("name", "type", "defaultValue"), first.keys, "the first shape, whole")
        assertEquals(HISTORICAL, ParameterContractCodec.decodeParameterContract(encoded))
    }

    private companion object {
        val HISTORICAL: List<ParameterSpec> = listOf(
            ParameterSpec("target", "string", ParameterDefault.Text("staging"), required = false),
            ParameterSpec("dryRun", "boolean", ParameterDefault.Flag(false), required = false),
            ParameterSpec("mode", "choice", choices = listOf("fast", "safe")),
        )
        const val HISTORICAL_DIGEST: String =
            "9c06b3f5bac15ec8837cbfb9e1e7134aa4e5a3e9c239f8afeae67a69637a7669"
        const val EMPTY_DIGEST: String =
            "f1ab6b1fa3e07be02cdd3816ad1c1c0f6a540c262e4c805f208a901850e5dde0"
        const val EMPTY_TEXT_DIGEST: String =
            "168a8f617d55ceba8db4f93015d8b58a17eaf5067ac253291215e1da220669a3"
        const val ABSENT_DEFAULT_DIGEST: String =
            "85025a9411d0cea0e205b3b351b558e534cf5f8e44582925ca6d1f7110f3b969"
    }
}
