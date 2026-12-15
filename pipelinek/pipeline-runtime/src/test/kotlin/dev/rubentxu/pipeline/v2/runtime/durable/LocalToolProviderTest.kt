package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.io.TempDir

/**
 * The local provider over installations already on this machine.
 *
 * The guarantee under trial is verification at acquisition: a release is
 * handed over only when the installation found locally agrees with the
 * requirement — name, version and pinned digest — and every directory and
 * export it declares stays inside its own installation. Each disagreement
 * answers with its own named case.
 */
class LocalToolProviderTest {

    @TempDir
    lateinit var root: Path

    private fun install(
        name: String = "probe",
        version: String = "1",
        digest: String = "sha256:probe-1",
        descriptorName: String = name,
        descriptorVersion: String = version,
        exports: String = "\"PROBE_HOME\": \".\"",
        binDirs: String = "[\"bin\"]",
    ): Path {
        val installation = root.resolve(name).resolve(version)
        Files.createDirectories(installation.resolve("bin"))
        Files.writeString(
            installation.resolve("bin").resolve(name),
            "#!/bin/sh\necho $version\n",
        )
        Files.writeString(
            installation.resolve("tool.json"),
            """
            {"name":"$descriptorName","version":"$descriptorVersion","digest":"$digest","binDirs":$binDirs,"exports":{$exports}}
            """.trimIndent(),
        )
        return installation
    }

    private fun provider() = LocalToolProvider(root)

    private fun requirement(version: String = "1", digest: String? = null) = ToolRequirement(
        name = "probe",
        version = version,
        digest = digest?.let(::Digest),
    )

    @Test
    fun `an installed release that satisfies the requirement is acquired verified`() {
        val installation = install()

        val acquired = assertInstanceOf<ToolAcquisition.Acquired>(
            provider().acquire(requirement(digest = "sha256:probe-1")),
        )

        val materialization = acquired.handle.materialization
        assertEquals("probe", materialization.release.name)
        assertEquals("1", materialization.release.version)
        assertEquals(Digest("sha256:probe-1"), materialization.release.digest)
        assertEquals(
            installation.toAbsolutePath().normalize().toString(),
            materialization.root,
        )
        assertEquals(
            listOf(installation.toAbsolutePath().normalize().resolve("bin").toString()),
            materialization.binDirectories,
        )
        assertEquals(
            installation.toAbsolutePath().normalize().toString(),
            materialization.exports["PROBE_HOME"],
            "an export of '.' is the installation root itself",
        )
        acquired.handle.close()
    }

    @Test
    fun `an absent tool is refused as not installed, by name`() {
        val refused = assertInstanceOf<ToolAcquisition.Refused>(provider().acquire(requirement()))

        val reason = assertInstanceOf<ToolRefusal.NotInstalled>(refused.reason)
        assertEquals(requirement(), reason.requirement)
        assertTrue(reason.message.contains("probe"))
    }

    @Test
    fun `a descriptor for another version is refused as a version mismatch`() {
        install(descriptorVersion = "9")

        val refused = assertInstanceOf<ToolAcquisition.Refused>(provider().acquire(requirement()))

        val reason = assertInstanceOf<ToolRefusal.VersionMismatch>(refused.reason)
        assertEquals("9", reason.installedVersion)
    }

    @Test
    fun `a digest the requirement pins and the descriptor disagrees with is refused by name`() {
        install()

        val refused = assertInstanceOf<ToolAcquisition.Refused>(
            provider().acquire(requirement(digest = "sha256:other")),
        )

        val reason = assertInstanceOf<ToolRefusal.DigestMismatch>(refused.reason)
        assertEquals(Digest("sha256:other"), reason.expected)
        assertEquals(Digest("sha256:probe-1"), reason.actual)
    }

    @Test
    fun `a descriptor naming another tool than its path is refused as invalid`() {
        install(descriptorName = "other")

        val refused = assertInstanceOf<ToolAcquisition.Refused>(provider().acquire(requirement()))

        assertInstanceOf<ToolRefusal.InvalidDescriptor>(refused.reason)
    }

    @Test
    fun `an export that escapes the installation is refused as invalid`() {
        install(exports = "\"PROBE_HOME\": \"../..\"")

        val refused = assertInstanceOf<ToolAcquisition.Refused>(provider().acquire(requirement()))

        assertInstanceOf<ToolRefusal.InvalidDescriptor>(refused.reason)
    }

    @Test
    fun `without a configured root every acquisition is refused as unconfigured`() {
        val refused = assertInstanceOf<ToolAcquisition.Refused>(
            LocalToolProvider(null).acquire(requirement()),
        )

        assertInstanceOf<ToolRefusal.Unconfigured>(refused.reason)
    }
}
