package dev.rubentxu.pipeline.v2.domain.tool

import dev.rubentxu.pipeline.v2.domain.Digest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The exact recipe a catalogue approves, as the pure values it is made of.
 *
 * The guarantee under trial is that approval is pinned before any installer
 * runs: the specification must name the recipe's own backend, tool and
 * version exactly, a fuzzy version cannot be written down, and a source is
 * approved only inside the boundary the catalogue stated.
 */
class ToolRecipeTest {

    private fun recipe(
        version: String = "1.2.3",
        platform: ToolPlatform = ToolPlatform("linux-x64"),
        backend: String = "fixture",
        toolSpec: String = "fixture:probe@1.2.3",
        source: String = "fixture://approved/probe/1.2.3",
        binDirs: List<String> = listOf("bin"),
    ) = ToolRecipe(
        name = "probe",
        version = version,
        platform = platform,
        backend = backend,
        toolSpec = toolSpec,
        source = source,
        binDirs = binDirs,
        exports = mapOf("PROBE_HOME" to "."),
        executables = listOf("bin/probe"),
    )

    @Test
    fun `an exact recipe is keyed by the requirement it answers`() {
        val approved = recipe()

        assertEquals(ToolRequirement("probe", "1.2.3"), approved.key)
        assertNull(approved.key.digest)
    }

    @Test
    fun `a specification naming another tool, backend or version is refused`() {
        assertThrows<IllegalArgumentException> { recipe(toolSpec = "fixture:other@1.2.3") }
        assertThrows<IllegalArgumentException> { recipe(toolSpec = "other:probe@1.2.3") }
        assertThrows<IllegalArgumentException> { recipe(toolSpec = "fixture:probe@9.9.9") }
        assertThrows<IllegalArgumentException> { recipe(toolSpec = "probe@1.2.3") }
    }

    @Test
    fun `a fuzzy version cannot be pinned`() {
        assertThrows<IllegalArgumentException> {
            recipe(version = "latest", toolSpec = "fixture:probe@latest")
        }
        assertThrows<IllegalArgumentException> {
            recipe(version = "lts", toolSpec = "fixture:probe@lts")
        }
    }

    @Test
    fun `absolute activation paths are refused because they cannot relocate`() {
        assertThrows<IllegalArgumentException> { recipe(binDirs = listOf("/opt/bin")) }
    }

    @Test
    fun `two recipes for one key and platform cannot both be approved`() {
        assertThrows<IllegalArgumentException> {
            ToolCatalogue(recipes = listOf(recipe(), recipe()))
        }
        val twoPlatforms = ToolCatalogue(
            recipes = listOf(recipe(), recipe(platform = ToolPlatform("macos-arm64"))),
        )
        assertEquals(
            listOf(ToolPlatform("linux-x64"), ToolPlatform("macos-arm64")),
            twoPlatforms.platformsFor("probe", "1.2.3"),
        )
        assertNull(twoPlatforms.recipeFor("probe", "1.2.3", ToolPlatform("windows-x64")))
    }

    @Test
    fun `a source is approved exactly or inside a stated prefix boundary`() {
        val catalogue = ToolCatalogue(allowedSources = listOf("fixture://approved/"))
        assertTrue(catalogue.sourceApproved("fixture://approved/probe/1"))
        assertTrue(catalogue.sourceApproved("fixture://approved/"))
        assertFalse(catalogue.sourceApproved("fixture://approved-evil/probe"))
        assertFalse(catalogue.sourceApproved("https://elsewhere.example/probe"))

        val exactOnly = ToolCatalogue(allowedSources = listOf("fixture://approved"))
        assertTrue(exactOnly.sourceApproved("fixture://approved"))
        assertFalse(exactOnly.sourceApproved("fixture://approved/probe"))

        assertFalse(ToolCatalogue().sourceApproved("fixture://approved/probe/1"))
    }

    @Test
    fun `a platform token holds one word and the current one is well formed`() {
        assertThrows<IllegalArgumentException> { ToolPlatform("linux x64") }
        assertThrows<IllegalArgumentException> { ToolPlatform("") }
        assertThrows<IllegalArgumentException> { ToolPlatform("linux/x64") }
        assertTrue(ToolPlatform.current().value.matches(Regex("[a-z0-9]+-[a-z0-9]+")))
    }

    @Test
    fun `install limits must all be positive`() {
        assertThrows<IllegalArgumentException> { ToolInstallLimits(timeoutSeconds = 0) }
        assertThrows<IllegalArgumentException> { ToolInstallLimits(maxOutputBytes = 0) }
        assertThrows<IllegalArgumentException> { ToolInstallLimits(maxInstalledBytes = -1) }
        assertThrows<IllegalArgumentException> { ToolInstallLimits(maxInstalledFiles = 0) }
    }

    @Test
    fun `the lock replaces the entry of its own key and platform only`() {
        val linux = entry(ToolPlatform("linux-x64"), "sha256:one")
        val macos = entry(ToolPlatform("macos-arm64"), "sha256:two")
        val replaced = ToolLock(entries = listOf(linux, macos))
            .withEntry(entry(ToolPlatform("linux-x64"), "sha256:three"))

        assertEquals(Digest("sha256:three"), replaced.find("probe", "1", ToolPlatform("linux-x64"))?.digest)
        assertEquals(Digest("sha256:two"), replaced.find("probe", "1", ToolPlatform("macos-arm64"))?.digest)
        assertThrows<IllegalArgumentException> {
            ToolLock(entries = listOf(linux, linux))
        }
    }

    private fun entry(platform: ToolPlatform, digest: String) = ToolLockEntry(
        name = "probe",
        version = "1",
        platform = platform,
        backend = "fixture",
        toolSpec = "fixture:probe@1",
        source = "fixture://approved/probe/1",
        digest = Digest(digest),
    )
}
