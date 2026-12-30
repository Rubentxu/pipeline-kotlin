package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.runtime.RunConfigurationOutcome
import dev.rubentxu.pipeline.v2.service.ServiceProviderReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The fingerprint of a request and the key it is stored under, decided from
 * the facts already read and from nothing else.
 *
 * ## The guarantee under trial
 *
 * That the same request, normalized the same way, is the same request: the
 * provider keys and the sensitive names are sorted and distinct before they
 * travel, the configuration travels in its canonical form, and a request
 * that carries nothing extra keeps the fingerprint it always had. And that
 * changing what the request carries —a name, a configuration value, a
 * parameter, a provider, a stash, a sensitive name— makes it another
 * request, whose fingerprint cannot be answered with the run of the first.
 *
 * ## The capacity this serves
 *
 * Whoever holds an idempotency key: a repeat of the same request gets the
 * run that started, and a different request under the same key is a
 * conflict, never the first request's run answered again.
 *
 * ## Why a table and no infrastructure
 *
 * The decision reads nothing and writes nothing: every row builds the facts
 * by hand, asks for the digest and compares it. A row that dropped a
 * carrier, unsorted a normalization or unprefixed a length turns red
 * without a process, a file or a clock being involved.
 */
class LaunchKeyTest {

    private fun configuration(values: Map<String, String>): RunConfiguration =
        (RunConfiguration.of(values) as RunConfigurationOutcome.Accepted).configuration

    private fun digestOf(
        script: String = "build.kts",
        workspace: String? = null,
        configuration: RunConfiguration = RunConfiguration.EMPTY,
        parameterContract: List<ParameterSpec> = emptyList(),
        parameters: Map<String, String> = emptyMap(),
        providers: ProviderBindings = ProviderBindings(),
        sensitiveParameters: List<String> = emptyList(),
    ): String = LaunchKey.digestOf(
        script,
        workspace,
        configuration,
        parameterContract,
        parameters,
        providers,
        sensitiveParameters,
    )

    private fun provider(name: String = "ldap", keys: List<String> = listOf("REGION")) =
        ProviderBindings(configurationProvider = ServiceProviderReference(name, keys))

    @Test
    fun `a request that carries nothing extra has the fingerprint it always had`() {
        val plain = digestOf()
        assertEquals(plain, digestOf(configuration = configuration(emptyMap())))
        assertEquals(plain, digestOf(providers = ProviderBindings()))
        assertEquals(plain, digestOf(sensitiveParameters = emptyList()))
    }

    @Test
    fun `the same provider normalized the same way is the same request`() {
        val ordered = digestOf(providers = provider(keys = listOf("REGION", "TEAM")))
        assertEquals(ordered, digestOf(providers = provider(keys = listOf("TEAM", "REGION"))))
        assertEquals(
            ordered,
            digestOf(providers = provider(keys = listOf("TEAM", "REGION", "TEAM", "REGION"))),
        )
    }

    @Test
    fun `the configuration in another order is the same request`() {
        assertEquals(
            digestOf(configuration = configuration(mapOf("A" to "1", "B" to "2"))),
            digestOf(configuration = configuration(mapOf("B" to "2", "A" to "1"))),
        )
    }

    @Test
    fun `the sensitive names normalized the same way are the same request`() {
        val names = digestOf(sensitiveParameters = listOf("TOKEN", "KEY"))
        assertEquals(names, digestOf(sensitiveParameters = listOf("KEY", "TOKEN", "KEY")))
    }

    @Test
    fun `changing a name changes the request`() {
        val plain = digestOf()
        assertTrue(plain != digestOf(script = "other.kts"), "another script is another request")
        assertTrue(plain != digestOf(workspace = "ws"), "a workspace is another request")
        assertTrue(
            digestOf(workspace = null) != digestOf(workspace = ""),
            "an absent workspace is not an empty one",
        )
        assertTrue(
            digestOf(script = "ab", workspace = "c") != digestOf(script = "a", workspace = "bc"),
            "the boundary between the names travels with them",
        )
    }

    @Test
    fun `changing the configuration changes the request`() {
        val plain = digestOf()
        val configured = digestOf(configuration = configuration(mapOf("A" to "1")))
        assertTrue(plain != configured, "a configuration is another request")
        assertTrue(
            configured != digestOf(configuration = configuration(mapOf("A" to "2"))),
            "another value is another request",
        )
        assertTrue(
            configured != digestOf(configuration = configuration(mapOf("B" to "1"))),
            "another name is another request",
        )
    }

    @Test
    fun `changing the parameters changes the request and their carrier is their own`() {
        val contract = listOf(ParameterSpec(name = "A", type = "String"))
        val plain = digestOf()
        val withParameter = digestOf(
            parameterContract = contract,
            parameters = mapOf("A" to "1"),
        )
        assertTrue(plain != withParameter, "a parameter value is another request")
        assertTrue(
            withParameter != digestOf(
                parameterContract = contract,
                parameters = mapOf("A" to "2"),
            ),
            "another delivered value is another request",
        )
        assertTrue(
            withParameter != digestOf(
                parameterContract = listOf(ParameterSpec(name = "A", type = "Int")),
                parameters = mapOf("A" to "1"),
            ),
            "another declared type is another request",
        )
        assertTrue(
            withParameter != digestOf(configuration = configuration(mapOf("A" to "1"))),
            "the same text as configuration is a different request",
        )
    }

    @Test
    fun `changing the provider changes the request`() {
        val plain = digestOf()
        val withProvider = digestOf(providers = provider())
        assertTrue(plain != withProvider, "naming a provider is another request")
        assertTrue(
            withProvider != digestOf(providers = provider(name = "other")),
            "another provider is another request",
        )
        assertTrue(
            withProvider != digestOf(providers = provider(keys = listOf("TEAM"))),
            "another key set is another request",
        )
        assertTrue(
            withProvider != digestOf(providers = provider(keys = listOf("REGION", "TEAM"))),
            "a key more is another request",
        )
    }

    @Test
    fun `changing a bound controller or a stash changes the request`() {
        val plain = digestOf()
        val credential = ProviderBindings(credentialProvider = "ctrl-a")
        val tool = ProviderBindings(toolProvider = "tools-a")
        assertTrue(
            plain != digestOf(providers = credential),
            "a credential controller is another request",
        )
        assertTrue(
            digestOf(providers = credential) !=
                digestOf(providers = ProviderBindings(credentialProvider = "ctrl-b")),
            "another credential controller is another request",
        )
        assertTrue(plain != digestOf(providers = tool), "a tool controller is another request")
        assertTrue(
            digestOf(providers = tool) !=
                digestOf(providers = ProviderBindings(toolProvider = "tools-b")),
            "another tool controller is another request",
        )
        val stashes = ProviderBindings(stashes = listOf("one", "two"))
        assertTrue(plain != digestOf(providers = stashes), "a stash import is another request")
        assertTrue(
            digestOf(providers = stashes) !=
                digestOf(providers = ProviderBindings(stashes = listOf("two", "one"))),
            "the stash imports travel in order",
        )
    }

    @Test
    fun `changing the sensitive names changes the request`() {
        val plain = digestOf()
        assertTrue(
            plain != digestOf(sensitiveParameters = listOf("TOKEN")),
            "a sensitive name is another request",
        )
        assertTrue(
            digestOf(sensitiveParameters = listOf("TOKEN")) !=
                digestOf(sensitiveParameters = listOf("KEY")),
            "another sensitive name is another request",
        )
    }

    @Test
    fun `the registry key is the credential digest and the client's key`() {
        assertEquals("digest-a:key-1", LaunchKey.registryKeyOf("digest-a", "key-1"))
        assertEquals(
            LaunchKey.registryKeyOf("digest-a", "key-1"),
            LaunchKey.registryKeyOf("digest-a", "key-1"),
        )
        assertTrue(
            LaunchKey.registryKeyOf("digest-a", "key-1") !=
                LaunchKey.registryKeyOf("digest-b", "key-1"),
            "another client with the same word is another request",
        )
        assertTrue(
            LaunchKey.registryKeyOf("digest-a", "key-1") !=
                LaunchKey.registryKeyOf("digest-a", "key-2"),
            "another key of the same client is another request",
        )
    }
}
