package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The declaration of a parameter that takes its texts from a provider, on the wire.
 *
 * ## The guarantee under trial
 *
 * That the wire carries the REFERENCE to the provider and never the texts it offers, that
 * the declaration survives the round trip, and that two declarations that differ only in the
 * provider they name do not share the digest that names them.
 *
 * ## Why the DIGEST is under trial
 *
 * Because the digest is what says that two declarations are the same contract. Two
 * declarations that ask a different provider are two contracts, and a digest they shared
 * would let one answer for the other.
 */
class ServiceOptionParametersTest {

    private fun dynamic(providerId: String) = ParameterSpec(
        name = "branch",
        type = "dynamic",
        options = ParameterOptionSource(
            providerId = providerId,
            dependencies = listOf(OptionDependency("repo", "string")),
        ),
    )

    @Test
    fun `the wire carries the reference to the provider and not the texts it offers`() {
        val contract = listOf(
            ParameterSpec(name = "repo", type = "string"),
            dynamic("git-repository"),
        )

        val encoded = ServiceCodec.encodeParameterContract(contract).jsonArray.last().jsonObject
        val options = encoded["options"]?.jsonObject

        assertEquals("git-repository", options?.get("provider")?.jsonPrimitive?.content)
        val dependencies = options?.get("dependencies")?.jsonArray
        assertEquals(1, dependencies?.size)
        assertEquals(
            "repo",
            dependencies?.get(0)?.jsonObject?.get("parameter")?.jsonPrimitive?.content,
        )
        assertEquals(
            "string",
            dependencies?.get(0)?.jsonObject?.get("type")?.jsonPrimitive?.content,
        )
        assertFalse(encoded.containsKey("choices"), "the wire carried the texts of the options")
    }

    @Test
    fun `the declaration survives the round trip`() {
        val contract = listOf(
            ParameterSpec(name = "repo", type = "string"),
            dynamic("git-repository"),
        )

        assertEquals(
            contract,
            ParameterContractCodec.decodeParameterContract(
                ServiceCodec.encodeParameterContract(contract),
            ),
        )
    }

    @Test
    fun `two declarations that differ only in the provider do not share the digest`() {
        assertNotEquals(
            ServiceCodec.parameterContractDigest(listOf(dynamic("git-repository"))),
            ServiceCodec.parameterContractDigest(listOf(dynamic("catalog-service"))),
        )
    }

    @Test
    fun `a declaration that names no provider survives the round trip`() {
        val contract = listOf(ParameterSpec(name = "target", type = "string"))

        assertTrue(
            ServiceCodec.parameterContractDigest(contract).length == 64,
            "the digest is not a SHA-256",
        )
        assertEquals(
            contract,
            ParameterContractCodec.decodeParameterContract(
                ServiceCodec.encodeParameterContract(contract),
            ),
        )
    }
}
