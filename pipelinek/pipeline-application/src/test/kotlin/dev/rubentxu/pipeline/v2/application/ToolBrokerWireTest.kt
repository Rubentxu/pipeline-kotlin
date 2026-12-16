package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The words a run and its tool broker say to each other.
 *
 * ## The guarantee under trial
 *
 * That a refusal is written in the fixed word of its case and read back with every fact
 * the case names —the requirement it was asked for and each field of its own— and that a
 * line which promises a fact it does not carry, or a word of no contract, is read as
 * nothing. A case that reached the wire without its facts could not be told from another
 * case by the run that has to act on it.
 *
 * ## Why this instrument
 *
 * The wire is pure text in and value out, so the cheapest thing that can fail is to
 * encode a refusal and decode its line. The provider test proves the same journey ends
 * in the refusal that was written; this one pins the words and the facts on the line.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ToolBrokerWireTest {

    private fun requirement() = ToolRequirement("probe", "1", Digest("sha256:probe-1"))

    @Test
    fun `an acquire request is read back as it was written`() {
        val line = ToolBrokerWire.encodeAcquire(TOKEN, "ask-1", 3L, requirement())

        val reading = ToolBrokerWire.decodeRequest(line)

        val read = assertInstanceOf(ToolBrokerWire.RequestReading.Read::class.java, reading)
        val acquire = assertInstanceOf(ToolBrokerWire.Request.Acquire::class.java, read.request)
        assertEquals(TOKEN, acquire.token)
        assertEquals("ask-1", acquire.idempotencyKey)
        assertEquals(3L, acquire.attempt)
        assertEquals(3L, acquire.acquisitionOrdinal, "the ordinal under its own name")
        assertEquals(requirement(), acquire.requirement)
        assertTrue(line.contains("\"acquisitionOrdinal\":3"), line)
    }

    @Test
    fun `an acquire line written before the ordinal had its own name is read as it was written`() {
        val line = """{"schema":"${ToolBrokerWire.SCHEMA}","token":"$TOKEN","op":"acquire",""" +
            """"idempotencyKey":"ask-1","attempt":3,"requirement":{"name":"probe","version":"1","digest":"sha256:probe-1"}}"""

        val reading = ToolBrokerWire.decodeRequest(line)

        val read = assertInstanceOf(ToolBrokerWire.RequestReading.Read::class.java, reading)
        val acquire = assertInstanceOf(ToolBrokerWire.Request.Acquire::class.java, read.request)
        assertEquals(3L, acquire.attempt)
        assertEquals(3L, acquire.acquisitionOrdinal)
    }

    @Test
    fun `an acquire line whose two ordinal words disagree is not a request`() {
        val line = """{"schema":"${ToolBrokerWire.SCHEMA}","token":"$TOKEN","op":"acquire",""" +
            """"idempotencyKey":"ask-1","attempt":3,"acquisitionOrdinal":4,""" +
            """"requirement":{"name":"probe","version":"1","digest":"sha256:probe-1"}}"""

        assertEquals(ToolBrokerWire.RequestReading.Unreadable, ToolBrokerWire.decodeRequest(line))
    }

    @Test
    fun `every refusal is written in its word and read back with its facts`() {
        val cases = listOf(
            ToolRefusal.NotInstalled(requirement()) to ToolBrokerWire.ResponseReading.Refused(
                word = "not-installed",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
            ),
            ToolRefusal.VersionMismatch(requirement(), "2") to ToolBrokerWire.ResponseReading.Refused(
                word = "version-mismatch",
                installedVersion = "2",
                actualDigest = null,
                reason = null,
                requirement = requirement(),
            ),
            ToolRefusal.DigestMismatch(
                requirement(),
                Digest("sha256:expected"),
                Digest("sha256:other"),
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "digest-mismatch",
                installedVersion = null,
                actualDigest = "sha256:other",
                reason = null,
                requirement = requirement(),
                expectedDigest = "sha256:expected",
            ),
            ToolRefusal.InvalidDescriptor(
                requirement(),
                "the descriptor does not hold its shape",
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "invalid-descriptor",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                detail = "the descriptor does not hold its shape",
            ),
            ToolRefusal.Unconfigured to ToolBrokerWire.ResponseReading.Refused(
                word = "unconfigured",
                installedVersion = null,
                actualDigest = null,
                reason = null,
            ),
            ToolRefusal.Unavailable("provider-gone") to ToolBrokerWire.ResponseReading.Refused(
                word = "unavailable",
                installedVersion = null,
                actualDigest = null,
                reason = "provider-gone",
            ),
            ToolRefusal.DuplicateTool("probe") to ToolBrokerWire.ResponseReading.Refused(
                word = "duplicate-tool",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                name = "probe",
            ),
            ToolRefusal.ConflictingExports(
                "PROBE_HOME",
                "probe",
                "other-tool",
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "conflicting-exports",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                variable = "PROBE_HOME",
                firstTool = "probe",
                secondTool = "other-tool",
            ),
            ToolRefusal.ReservedExport("PATH", "probe") to ToolBrokerWire.ResponseReading.Refused(
                word = "reserved-export",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                variable = "PATH",
                tool = "probe",
            ),
            ToolRefusal.CatalogueInvalid("the catalogue schema is not 1") to
                ToolBrokerWire.ResponseReading.Refused(
                    word = "catalogue-invalid",
                    installedVersion = null,
                    actualDigest = null,
                    reason = null,
                    detail = "the catalogue schema is not 1",
                ),
        )

        for ((refusal, expected) in cases) {
            val line = ToolBrokerWire.encodeRefused(refusal)

            assertTrue(
                line.contains("\"refusal\":\"${expected.word}\""),
                "the refusal travels in its word: $line",
            )
            assertEquals(expected, ToolBrokerWire.decodeResponse(line), "the facts arrive: $line")
        }
    }

    @Test
    fun `every catalogue refusal is written in its word and read back with its facts`() {
        val cases = listOf(
            ToolRefusal.IncompatiblePlatform(
                requirement(),
                "macos-arm64",
                "linux-x64",
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "incompatible-platform",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                requiredPlatform = "macos-arm64",
                actualPlatform = "linux-x64",
            ),
            ToolRefusal.BackendNotAllowed(requirement(), "mise") to ToolBrokerWire.ResponseReading.Refused(
                word = "backend-not-allowed",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                backend = "mise",
            ),
            ToolRefusal.SourceNotApproved(
                requirement(),
                "https://example.invalid/probe.tgz",
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "source-not-approved",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                source = "https://example.invalid/probe.tgz",
            ),
            ToolRefusal.InstallerUnavailable("the installer binary is missing") to
                ToolBrokerWire.ResponseReading.Refused(
                    word = "installer-unavailable",
                    installedVersion = null,
                    actualDigest = null,
                    reason = null,
                    detail = "the installer binary is missing",
                ),
            ToolRefusal.InstallationFailed(
                requirement(),
                "the installer refused",
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "installation-failed",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                detail = "the installer refused",
            ),
            ToolRefusal.InstallationTimedOut(requirement(), 30L) to ToolBrokerWire.ResponseReading.Refused(
                word = "installation-timed-out",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                timeoutSeconds = 30L,
            ),
            ToolRefusal.InstallationCancelled(requirement()) to ToolBrokerWire.ResponseReading.Refused(
                word = "installation-cancelled",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
            ),
            ToolRefusal.OfflineUnavailable(requirement()) to ToolBrokerWire.ResponseReading.Refused(
                word = "offline-unavailable",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
            ),
            ToolRefusal.ContentMismatch(
                requirement(),
                Digest("sha256:expected"),
                Digest("sha256:actual"),
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "content-mismatch",
                installedVersion = null,
                actualDigest = "sha256:actual",
                reason = null,
                requirement = requirement(),
                expectedDigest = "sha256:expected",
            ),
            ToolRefusal.NotRelocatable(
                requirement(),
                "the tree carries an absolute path",
            ) to ToolBrokerWire.ResponseReading.Refused(
                word = "not-relocatable",
                installedVersion = null,
                actualDigest = null,
                reason = null,
                requirement = requirement(),
                detail = "the tree carries an absolute path",
            ),
        )

        for ((refusal, expected) in cases) {
            val line = ToolBrokerWire.encodeRefused(refusal)

            assertTrue(
                line.contains("\"refusal\":\"${expected.word}\""),
                "the refusal travels in its word: $line",
            )
            assertEquals(expected, ToolBrokerWire.decodeResponse(line), "the facts arrive: $line")
        }
    }

    @Test
    fun `a line written without the deciding facts is read as it was read`() {
        val cases = listOf(
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"not-installed"}""" to
                ToolBrokerWire.ResponseReading.Refused("not-installed", null, null, null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"version-mismatch","installedVersion":"2"}""" to
                ToolBrokerWire.ResponseReading.Refused("version-mismatch", "2", null, null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"digest-mismatch","actualDigest":"sha256:other"}""" to
                ToolBrokerWire.ResponseReading.Refused("digest-mismatch", null, "sha256:other", null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"invalid-descriptor"}""" to
                ToolBrokerWire.ResponseReading.Refused("invalid-descriptor", null, null, null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"unconfigured"}""" to
                ToolBrokerWire.ResponseReading.Refused("unconfigured", null, null, null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"unavailable","reason":"provider-gone"}""" to
                ToolBrokerWire.ResponseReading.Refused("unavailable", null, null, "provider-gone"),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"unavailable","reason":"composition-refused"}""" to
                ToolBrokerWire.ResponseReading.Refused("unavailable", null, null, "composition-refused"),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"request-not-readable"}""" to
                ToolBrokerWire.ResponseReading.Refused("request-not-readable", null, null, null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"session-not-recognized"}""" to
                ToolBrokerWire.ResponseReading.Refused("session-not-recognized", null, null, null),
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"broker-failed"}""" to
                ToolBrokerWire.ResponseReading.Refused("broker-failed", null, null, null),
        )

        for ((line, expected) in cases) {
            assertEquals(expected, ToolBrokerWire.decodeResponse(line), "the line reads as before: $line")
        }
    }

    @Test
    fun `a case missing a fact its word promises is read as nothing`() {
        val requirementJson = """{"name":"probe","version":"1","digest":"sha256:probe-1"}"""
        fun line(refusalJson: String): String =
            """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,$refusalJson}"""

        val lines = listOf(
            line(""""refusal":"some-future-refusal""""),
            line(""""refusal":"duplicate-tool""""),
            line(""""refusal":"catalogue-invalid""""),
            line(""""refusal":"incompatible-platform","requirement":$requirementJson"""),
            line(""""refusal":"installation-timed-out","requirement":$requirementJson,"timeoutSeconds":"30""""),
            line(""""refusal":"offline-unavailable""""),
            line(""""refusal":"content-mismatch","requirement":$requirementJson,"expectedDigest":"sha256:expected""""),
        )

        for (line in lines) {
            assertEquals(
                ToolBrokerWire.ResponseReading.Unreadable,
                ToolBrokerWire.decodeResponse(line),
                "the line promises a fact it does not carry: $line",
            )
        }
    }

    @Test
    fun `a refusal line is one line and names its schema`() {
        val line = ToolBrokerWire.encodeRefused(
            ToolRefusal.InstallationFailed(requirement(), "first\nsecond"),
        )

        assertTrue(line.contains(ToolBrokerWire.SCHEMA), "the line says which contract it speaks: $line")
        assertFalse(line.contains('\n'), "a refusal is one line, whatever its detail holds: $line")
    }

    private companion object {
        const val TOKEN: String = "session-token"
    }
}
