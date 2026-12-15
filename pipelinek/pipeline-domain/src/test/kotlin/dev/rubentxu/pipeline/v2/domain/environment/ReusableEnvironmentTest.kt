package dev.rubentxu.pipeline.v2.domain.environment

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.credentials.FileBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePasswordBindingSpec
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reusable environment as a pure definition: composition, pins and lock.
 *
 * The guarantee under trial is that one algorithm decides what a scope
 * publishes — the tool composition owns `PATH`, plain variables and tool
 * exports by different sources refuse instead of one silently winning, and
 * a pinned reference refuses any definition that is not the pinned one.
 */
class ReusableEnvironmentTest {

    private val materialization = ToolMaterialization(
        release = ToolRelease("probe", "1", Digest("sha256:probe-1")),
        root = "/opt/tools/probe/1",
        binDirectories = listOf("/opt/tools/probe/1/bin"),
        exports = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
    )

    private fun definition(
        variables: Map<String, String> = mapOf("TARGET" to "staging"),
        credentials: List<dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec> = listOf(
            StringBindingSpec(CredentialsId("deploy-key"), "DEPLOY_KEY"),
            FileBindingSpec(CredentialsId("keystore"), "KEYSTORE_FILE"),
        ),
    ) = ReusableEnvironment(
        name = "java-deploy",
        revision = "2026-01",
        tools = listOf(ToolRequirement("probe", "1")),
        variables = EnvironmentSpec(variables),
        credentials = credentials,
    )

    @Test
    fun `composition lays plain variables over the tool composition and checks credential names`() {
        val composed = assertInstanceOf(
            EnvironmentComposition.Composed::class.java,
            composeReusableEnvironment("/usr/bin", definition(), listOf(materialization)),
        )

        assertTrue(
            composed.environment.getValue("PATH").startsWith("/opt/tools/probe/1/bin"),
            "the activated directory leads PATH: ${composed.environment["PATH"]}",
        )
        assertTrue(composed.environment.getValue("PATH").endsWith("/usr/bin"))
        assertEquals("/opt/tools/probe/1", composed.environment["PROBE_HOME"])
        assertEquals("staging", composed.environment["TARGET"])
        assertEquals(
            setOf("PATH", "PROBE_HOME", "TARGET"),
            composed.environment.keys,
            "credential variables are checked here and valued by the lease, never composed as plain text",
        )
    }

    @Test
    fun `without tools no PATH is synthesized over the parent`() {
        val plain = ReusableEnvironment(
            name = "plain",
            revision = "1",
            variables = EnvironmentSpec(mapOf("TARGET" to "staging")),
        )

        val composed = assertInstanceOf(
            EnvironmentComposition.Composed::class.java,
            composeReusableEnvironment(null, plain, emptyList()),
        )

        assertEquals(mapOf("TARGET" to "staging"), composed.environment)
    }

    @Test
    fun `two sources publishing one variable refuse the composition`() {
        val clash = definition(variables = mapOf("PROBE_HOME" to "/elsewhere"))

        val refused = assertInstanceOf(
            EnvironmentComposition.Refused::class.java,
            composeReusableEnvironment("/usr/bin", clash, listOf(materialization)),
        )

        val conflict = assertInstanceOf(EnvironmentRefusal.ConflictingVariable::class.java, refused.reason)
        assertEquals("PROBE_HOME", conflict.variable)
        assertEquals(EnvironmentVariableSource.TOOLS, conflict.firstSource)
        assertEquals(EnvironmentVariableSource.VARIABLES, conflict.secondSource)
    }

    @Test
    fun `a plain PATH and a credential PATH are reserved to the tool composition`() {
        val plainPath = definition(variables = mapOf("PATH" to "/custom/bin"))
        val plainRefused = assertInstanceOf(
            EnvironmentComposition.Refused::class.java,
            composeReusableEnvironment("/usr/bin", plainPath, listOf(materialization)),
        )
        assertInstanceOf(EnvironmentRefusal.ReservedVariable::class.java, plainRefused.reason)

        val credentialPath = definition(
            credentials = listOf(StringBindingSpec(CredentialsId("deploy-key"), "PATH")),
        )
        val credentialRefused = assertInstanceOf(
            EnvironmentComposition.Refused::class.java,
            composeReusableEnvironment("/usr/bin", credentialPath, listOf(materialization)),
        )
        assertInstanceOf(EnvironmentRefusal.ReservedVariable::class.java, credentialRefused.reason)
    }

    @Test
    fun `a credential kind the activation does not negotiate is refused by name`() {
        val definition = definition(
            credentials = listOf(
                UsernamePasswordBindingSpec(CredentialsId("deploy-user"), "DEPLOY_USER", "DEPLOY_PASSWORD"),
            ),
        )

        val refused = assertInstanceOf(
            EnvironmentComposition.Refused::class.java,
            composeReusableEnvironment("/usr/bin", definition, listOf(materialization)),
        )

        val unsupported = assertInstanceOf(
            EnvironmentRefusal.UnsupportedCredentialType::class.java,
            refused.reason,
        )
        assertEquals("usernamePassword", unsupported.kind)
        assertEquals(CredentialsId("deploy-user"), unsupported.credentialsId)
        assertInstanceOf(
            EnvironmentRefusal.UnsupportedCredentialType::class.java,
            EnvironmentReference("java-deploy").checkAgainst(definition),
        )
    }

    @Test
    fun `pinned revision and lock refuse any other definition`() {
        val definition = definition()
        val pinned = definition.pinnedReference()

        assertNull(pinned.checkAgainst(definition), "the pinned reference accepts its own definition")
        assertInstanceOf(
            EnvironmentRefusal.RevisionMismatch::class.java,
            EnvironmentReference("java-deploy", revision = "2025-01").checkAgainst(definition),
        )
        assertInstanceOf(
            EnvironmentRefusal.LockMismatch::class.java,
            EnvironmentReference("java-deploy", revision = "2026-01", lock = Digest("sha256:other"))
                .checkAgainst(definition),
        )
        assertInstanceOf(
            EnvironmentRefusal.InvalidDefinition::class.java,
            pinned.checkAgainst(definition.copy(name = "other")),
        )
    }

    @Test
    fun `the lock changes when any source of the definition changes`() {
        val base = definition().lockDigest()
        val moved = definition(variables = mapOf("TARGET" to "production")).lockDigest()
        val noTools = ReusableEnvironment(
            name = "java-deploy",
            revision = "2026-01",
            variables = EnvironmentSpec(mapOf("TARGET" to "staging")),
            credentials = definition().credentials,
        ).lockDigest()

        assertTrue(base != moved, "a changed variable changes the lock")
        assertTrue(base != noTools, "a dropped tool changes the lock")
        assertEquals(base, definition().lockDigest(), "the same definition locks the same")
    }
}
