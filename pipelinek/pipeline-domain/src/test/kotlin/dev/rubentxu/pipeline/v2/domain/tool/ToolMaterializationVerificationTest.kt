package dev.rubentxu.pipeline.v2.domain.tool

import dev.rubentxu.pipeline.v2.domain.Digest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The verification every provider applies to a materialization it is handed.
 *
 * The guarantee under trial: a materialization satisfies a requirement only when it is the
 * tool, the version and — when pinned — the digest that were asked for, and every directory
 * and export it carries lies inside its root. Anything else is refused with the named case,
 * because a release that only resembles the requirement is a different tool than declared.
 */
class ToolMaterializationVerificationTest {

    private fun requirement() = ToolRequirement("probe", "1", Digest("sha256:probe-1"))

    private fun materialization(
        name: String = "probe",
        version: String = "1",
        digest: String = "sha256:probe-1",
        root: String = "/opt/tools/probe/1",
        binDirectories: List<String> = listOf("/opt/tools/probe/1/bin"),
        exports: Map<String, String> = mapOf("PROBE_HOME" to "/opt/tools/probe/1"),
    ) = ToolMaterialization(
        release = ToolRelease(name, version, Digest(digest)),
        root = root,
        binDirectories = binDirectories,
        exports = exports,
    )

    @Test
    fun `the materialization that is the asked release verifies`() {
        assertNull(materialization().verificationRefusal(requirement()))
    }

    @Test
    fun `a materialization without a pinned digest verifies against an unpinned requirement`() {
        assertNull(materialization(digest = "sha256:other").verificationRefusal(ToolRequirement("probe", "1")))
    }

    @Test
    fun `another tool is refused as an invalid descriptor naming what was required`() {
        val refusal = materialization(name = "other").verificationRefusal(requirement())

        val invalid = assertInstanceOf(ToolRefusal.InvalidDescriptor::class.java, refusal)
        assertEquals(requirement(), invalid.requirement)
    }

    @Test
    fun `another version is refused as a version mismatch naming the installed one`() {
        val refusal = materialization(version = "2").verificationRefusal(requirement())

        val mismatch = assertInstanceOf(ToolRefusal.VersionMismatch::class.java, refusal)
        assertEquals("2", mismatch.installedVersion)
    }

    @Test
    fun `another digest than the pinned one is refused as a digest mismatch`() {
        val refusal = materialization(digest = "sha256:probe-2").verificationRefusal(requirement())

        val mismatch = assertInstanceOf(ToolRefusal.DigestMismatch::class.java, refusal)
        assertEquals(Digest("sha256:probe-1"), mismatch.expected)
        assertEquals(Digest("sha256:probe-2"), mismatch.actual)
    }

    @Test
    fun `a directory outside the root is refused`() {
        val refusal = materialization(binDirectories = listOf("/opt/tools/probe/1/bin", "/etc"))
            .verificationRefusal(requirement())

        assertInstanceOf(ToolRefusal.InvalidDescriptor::class.java, refusal)
    }

    @Test
    fun `an export outside the root is refused`() {
        val refusal = materialization(exports = mapOf("PROBE_HOME" to "/opt/tools/other"))
            .verificationRefusal(requirement())

        assertInstanceOf(ToolRefusal.InvalidDescriptor::class.java, refusal)
    }

    @Test
    fun `a directory that climbs out of the root with a relative path is refused`() {
        val refusal = materialization(binDirectories = listOf("../escape"))
            .verificationRefusal(requirement())

        assertInstanceOf(ToolRefusal.InvalidDescriptor::class.java, refusal)
    }

    @Test
    fun `a relative directory inside the root verifies`() {
        assertNull(
            materialization(binDirectories = listOf("bin")).verificationRefusal(requirement()),
            "a relative directory is read against the root it belongs to",
        )
    }
}
