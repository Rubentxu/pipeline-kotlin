package dev.rubentxu.pipeline.v2.runtime.durable.environment

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The catalogue resolution of a reusable environment reference.
 *
 * Resolution is a lookup: it verifies the pins the reference carries and
 * acquires nothing. A catalogue that cannot be read as written, or that
 * publishes one name twice, refuses instead of answering by guesswork.
 */
class LocalEnvironmentProviderTest {

    @TempDir
    lateinit var temp: Path

    private fun catalogue(text: String): Path {
        val path = temp.resolve("environments.json")
        Files.writeString(path, text)
        return path
    }

    @Test
    fun `an unconfigured catalogue refuses instead of guessing a source`() {
        val resolution = LocalEnvironmentProvider(null).resolve(EnvironmentReference("java-deploy"))

        val refused = assertInstanceOf(EnvironmentResolution.Refused::class.java, resolution)
        assertInstanceOf(EnvironmentRefusal.Unavailable::class.java, refused.reason)
    }

    @Test
    fun `an unpublished name is not found`() {
        val provider = LocalEnvironmentProvider(
            catalogue("""{"schema":1,"environments":[{"name":"other","revision":"1","variables":{"A":"1"}}]}"""),
        )

        val resolution = provider.resolve(EnvironmentReference("java-deploy"))

        val refused = assertInstanceOf(EnvironmentResolution.Refused::class.java, resolution)
        assertInstanceOf(EnvironmentRefusal.NotFound::class.java, refused.reason)
    }

    @Test
    fun `a name published twice refuses the catalogue`() {
        val provider = LocalEnvironmentProvider(
            catalogue(
                """{"schema":1,"environments":[""" +
                    """{"name":"java-deploy","revision":"1","variables":{"A":"1"}},""" +
                    """{"name":"java-deploy","revision":"2","variables":{"A":"2"}}]}""",
            ),
        )

        val resolution = provider.resolve(EnvironmentReference("java-deploy"))

        val refused = assertInstanceOf(EnvironmentResolution.Refused::class.java, resolution)
        val invalid = assertInstanceOf(EnvironmentRefusal.InvalidDefinition::class.java, refused.reason)
        assertEquals(
            true,
            invalid.message.contains("more than once"),
            "the refusal names the duplication: ${invalid.message}",
        )
    }

    @Test
    fun `a credential kind the activation does not negotiate is refused at resolution`() {
        val provider = LocalEnvironmentProvider(
            catalogue(
                """{"schema":1,"environments":[{"name":"java-deploy","revision":"1","credentials":[""" +
                    """{"kind":"usernamePassword","credentialsId":"deploy-user",""" +
                    """"usernameVariable":"DEPLOY_USER","passwordVariable":"DEPLOY_PASSWORD"}]}]}""",
            ),
        )

        val resolution = provider.resolve(EnvironmentReference("java-deploy", revision = "1"))

        val refused = assertInstanceOf(EnvironmentResolution.Refused::class.java, resolution)
        val unsupported = assertInstanceOf(
            EnvironmentRefusal.UnsupportedCredentialType::class.java,
            refused.reason,
        )
        assertEquals("usernamePassword", unsupported.kind)
        assertEquals(CredentialsId("deploy-user"), unsupported.credentialsId)
    }

    @Test
    fun `a resolved definition carries references and no credential value`() {
        val provider = LocalEnvironmentProvider(
            catalogue(
                """{"schema":1,"environments":[{"name":"java-deploy","revision":"1","credentials":[""" +
                    """{"kind":"string","credentialsId":"deploy-key","variable":"DEPLOY_KEY"}]}]}""",
            ),
        )

        val resolved = assertInstanceOf(
            EnvironmentResolution.Resolved::class.java,
            provider.resolve(EnvironmentReference("java-deploy", revision = "1")),
        )

        assertEquals(
            listOf(StringBindingSpec(CredentialsId("deploy-key"), "DEPLOY_KEY")),
            resolved.definition.credentials,
            "the definition binds the credential by reference, not by value",
        )
    }
}
