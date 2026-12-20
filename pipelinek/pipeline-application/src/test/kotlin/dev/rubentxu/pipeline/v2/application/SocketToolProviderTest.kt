package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The tool provider of a supervised run, against a broker double.
 *
 * ## The guarantee under trial
 *
 * That the run asks its broker for every tool and for nothing else: a grant is verified here
 * before anything is activated, a refusal arrives as the refusal it names, a lost answer is
 * asked again with the identical line —same idempotency key— and a broker that cannot be
 * reached is a named refusal, never a look at the installations of this machine. Closing the
 * handle releases the acquisition exactly once.
 *
 * ## Why this instrument
 *
 * The link is the seam the run owns: everything above it —verification, refusal words,
 * repetition, release— is pure against it, and the broker side is proved against the real
 * service by the integration row.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SocketToolProviderTest {

    @TempDir
    lateinit var temp: Path

    private lateinit var root: Path
    private lateinit var bin: Path

    @BeforeEach
    fun install() {
        root = Files.createDirectories(temp.resolve("tools/probe/1"))
        bin = Files.createDirectories(root.resolve("bin"))
    }

    private fun requirement() = ToolRequirement("probe", "1", Digest("sha256:probe-1"))

    private fun materialization(
        digest: String = "sha256:probe-1",
        binDirectories: List<String> = listOf(bin.toString()),
        exports: Map<String, String> = mapOf("PROBE_HOME" to root.toString()),
    ) = ToolMaterialization(
        release = ToolRelease("probe", "1", Digest(digest)),
        root = root.toString(),
        binDirectories = binDirectories,
        exports = exports,
    )

    private fun provider(link: CredentialBrokerLink, token: String? = TOKEN): SocketToolProvider =
        SocketToolProvider(link, token)

    @Test
    fun `a grant is acquired after verification and closing the handle releases it exactly once`() {
        val link = FakeLink(ToolBrokerWire.encodeGranted("rev-1", materialization()), released())
        val acquisition = provider(link).acquire(requirement())

        val acquired = assertInstanceOf(ToolAcquisition.Acquired::class.java, acquisition)
        assertEquals(materialization(), acquired.handle.materialization)
        val request = link.written.single()
        assertTrue(request.contains("\"op\":\"acquire\""), request)
        assertTrue(request.contains("\"attempt\":1"), "the first acquisition of the run: $request")
        assertTrue(
            request.contains("\"acquisitionOrdinal\":1"),
            "the ordinal travels under its own name beside the older word: $request",
        )

        acquired.handle.close()
        acquired.handle.close()

        assertEquals(2, link.written.size, "the release was sent once and the second close sent nothing")
        val release = link.written[1]
        assertTrue(release.contains("\"op\":\"release\""), release)
        assertTrue(
            release.contains("idempotencyKey") && request.contains("idempotencyKey"),
            "acquire and release name the same key",
        )
    }

    @Test
    fun `each acquisition is numbered in the order this run asks`() {
        val link = FakeLink(
            refusedWordLine("session-not-recognized"),
            refusedWordLine("session-not-recognized"),
        )
        val provider = provider(link)

        provider.acquire(requirement())
        provider.acquire(requirement())

        assertTrue(link.written[0].contains("\"attempt\":1"), link.written[0])
        assertTrue(link.written[1].contains("\"attempt\":2"), link.written[1])
    }

    @Test
    fun `a run with no token refuses by name and asks nobody`() {
        val link = FakeLink()

        val acquisition = provider(link, token = null).acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertEquals(ToolRefusal.Unavailable(SocketToolProvider.UNREACHABLE), refused.reason)
        assertTrue(link.written.isEmpty())
    }

    @Test
    fun `an answer that is lost is asked again with the identical line`() {
        val link = FakeLink(ToolBrokerWire.encodeGranted("rev-1", materialization()), failures = 1)

        val acquisition = provider(link).acquire(requirement())

        assertInstanceOf(ToolAcquisition.Acquired::class.java, acquisition)
        assertEquals(2, link.written.size, "the ask travelled twice")
        assertEquals(link.written[0], link.written[1], "the repetition carries the same idempotency key")
    }

    @Test
    fun `a broker that cannot be reached is a named refusal and nothing else is tried`() {
        val link = FakeLink(failures = Int.MAX_VALUE)

        val acquisition = provider(link).acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertEquals(ToolRefusal.Unavailable(SocketToolProvider.UNREACHABLE), refused.reason)
        assertEquals(2, link.written.size, "one repetition and then the named refusal")
    }

    @Test
    fun `a timed-out exchange is repeated with the identical line until the broker answers`() {
        val link = FakeLink(
            ToolBrokerWire.encodeGranted("rev-1", materialization()),
            timeouts = 3,
        )
        val provider = SocketToolProvider(link, TOKEN, 60_000L)

        val acquisition = provider.acquire(requirement())

        assertInstanceOf(ToolAcquisition.Acquired::class.java, acquisition)
        assertEquals(4, link.written.size, "three silent windows and then the answer")
        assertTrue(
            link.written.all { it == link.written[0] },
            "every repetition rejoins the same ask with the identical line",
        )
    }

    @Test
    fun `an ask whose exchanges keep timing out is refused as provider timeout when its waiting budget ends`() {
        val link = FakeLink(timeouts = Int.MAX_VALUE)
        val provider = SocketToolProvider(link, TOKEN, 1L)

        val acquisition = provider.acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertEquals(ToolRefusal.Unavailable("provider-timeout"), refused.reason)
        assertTrue(link.written.isNotEmpty() && link.written.all { it == link.written[0] })
    }

    @Test
    fun `an answer that is not the contract is a named refusal`() {
        val link = FakeLink("not an answer at all")

        val acquisition = provider(link).acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertEquals(ToolRefusal.Unavailable(SocketToolProvider.ANSWER_NOT_READABLE), refused.reason)
    }

    @Test
    fun `each refusal word arrives as the refusal it names`() {
        fun refusedBy(line: String): ToolRefusal =
            assertInstanceOf(
                ToolAcquisition.Refused::class.java,
                provider(FakeLink(line)).acquire(requirement()),
            ).reason

        assertEquals(ToolRefusal.NotInstalled(requirement()), refusedBy(ToolBrokerWire.encodeRefused(ToolRefusal.NotInstalled(requirement()))))
        assertEquals(
            ToolRefusal.VersionMismatch(requirement(), "2"),
            refusedBy(ToolBrokerWire.encodeRefused(ToolRefusal.VersionMismatch(requirement(), "2"))),
        )
        assertEquals(
            ToolRefusal.DigestMismatch(requirement(), Digest("sha256:probe-1"), Digest("sha256:other")),
            refusedBy(
                ToolBrokerWire.encodeRefused(
                    ToolRefusal.DigestMismatch(requirement(), Digest("sha256:probe-1"), Digest("sha256:other")),
                ),
            ),
        )
        assertEquals(
            ToolRefusal.Unavailable("provider-gone"),
            refusedBy(
                """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"unavailable","reason":"provider-gone"}""",
            ),
        )
        assertEquals(
            ToolRefusal.Unavailable("session-not-recognized"),
            refusedBy(refusedWordLine("session-not-recognized")),
        )
        assertEquals(
            ToolRefusal.Unconfigured,
            refusedBy(ToolBrokerWire.encodeRefused(ToolRefusal.Unconfigured)),
        )
    }

    @Test
    fun `every refusal arrives as the refusal that was written`() {
        val expected = listOf<ToolRefusal>(
            ToolRefusal.NotInstalled(requirement()),
            ToolRefusal.VersionMismatch(requirement(), "2"),
            ToolRefusal.DigestMismatch(requirement(), Digest("sha256:expected"), Digest("sha256:other")),
            ToolRefusal.InvalidDescriptor(requirement(), "the descriptor does not hold its shape"),
            ToolRefusal.Unconfigured,
            ToolRefusal.Unavailable("provider-gone"),
            ToolRefusal.DuplicateTool("probe"),
            ToolRefusal.ConflictingExports("PROBE_HOME", "probe", "other-tool"),
            ToolRefusal.ReservedExport("PATH", "probe"),
            ToolRefusal.CatalogueInvalid("the catalogue schema is not 1"),
            ToolRefusal.IncompatiblePlatform(requirement(), "macos-arm64", "linux-x64"),
            ToolRefusal.BackendNotAllowed(requirement(), "mise"),
            ToolRefusal.SourceNotApproved(requirement(), "https://example.invalid/probe.tgz"),
            ToolRefusal.InstallerUnavailable("the installer binary is missing"),
            ToolRefusal.InstallationFailed(requirement(), "the installer refused"),
            ToolRefusal.InstallationTimedOut(requirement(), 30L),
            ToolRefusal.InstallationCancelled(requirement()),
            ToolRefusal.OfflineUnavailable(requirement()),
            ToolRefusal.ContentMismatch(requirement(), Digest("sha256:expected"), Digest("sha256:actual")),
            ToolRefusal.NotRelocatable(requirement(), "the tree carries an absolute path"),
        )

        for (refusal in expected) {
            val line = ToolBrokerWire.encodeRefused(refusal)
            val acquisition = provider(FakeLink(line)).acquire(requirement())

            val refused = assertInstanceOf(
                ToolAcquisition.Refused::class.java,
                acquisition,
                "the refusal was read: $refusal",
            )
            assertEquals(refusal, refused.reason, "the refusal survives its line: $line")
        }
    }

    @Test
    fun `a line that carries no deciding facts is read as it was read`() {
        fun refusedBy(line: String): ToolRefusal =
            assertInstanceOf(
                ToolAcquisition.Refused::class.java,
                provider(FakeLink(line)).acquire(requirement()),
            ).reason

        assertEquals(
            ToolRefusal.NotInstalled(requirement()),
            refusedBy("""{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"not-installed"}"""),
        )
        assertEquals(
            ToolRefusal.VersionMismatch(requirement(), requirement().version),
            refusedBy("""{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"version-mismatch"}"""),
        )
        assertEquals(
            ToolRefusal.InvalidDescriptor(requirement(), "the provider declared the installation invalid"),
            refusedBy("""{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"invalid-descriptor"}"""),
        )
        assertEquals(
            ToolRefusal.Unavailable("composition-refused"),
            refusedBy(
                """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"unavailable","reason":"composition-refused"}""",
            ),
        )
    }

    @Test
    fun `a grant of another digest than the pinned one is refused here`() {
        val link = FakeLink(ToolBrokerWire.encodeGranted("rev-1", materialization(digest = "sha256:other")))

        val acquisition = provider(link).acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertInstanceOf(ToolRefusal.DigestMismatch::class.java, refused.reason)
    }

    @Test
    fun `a grant whose directory leaves its root is refused here`() {
        val outside = materialization(binDirectories = listOf("/etc"))
        val link = FakeLink(ToolBrokerWire.encodeGranted("rev-1", outside))

        val acquisition = provider(link).acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertInstanceOf(ToolRefusal.InvalidDescriptor::class.java, refused.reason)
    }

    @Test
    fun `a grant whose directory does not exist on this machine is refused here`() {
        val missing = materialization(binDirectories = listOf(root.resolve("nope").toString()))
        val link = FakeLink(ToolBrokerWire.encodeGranted("rev-1", missing))

        val acquisition = provider(link).acquire(requirement())

        val refused = assertInstanceOf(ToolAcquisition.Refused::class.java, acquisition)
        assertInstanceOf(ToolRefusal.InvalidDescriptor::class.java, refused.reason)
    }


    /** The answer line that refuses with a fixed word and nothing else. */
    private fun refusedWordLine(word: String): String =
        """{"schema":"${ToolBrokerWire.SCHEMA}","ok":false,"refusal":"$word"}"""

    private fun released(): String = ToolBrokerWire.encodeReleased(true)

    private companion object {
        const val TOKEN: String = "session-token"
    }

    /**
     * A link that answers with the lines it was given, fails the first [failures] exchanges and
     * times out the first [timeouts].
     */
    private class FakeLink(
        private vararg val answers: String,
        private val failures: Int = 0,
        private val timeouts: Int = 0,
    ) : CredentialBrokerLink {

        /** The lines it was asked with, in order. */
        val written = mutableListOf<String>()

        private var index = 0

        private var timedOut = 0

        override fun exchange(line: String): String {
            written += line
            if (timedOut < timeouts) {
                timedOut++
                throw CredentialBrokerRefusedException(null, CredentialBrokerRefusal.BROKER_TIMED_OUT)
            }
            if (written.size <= failures) throw java.io.IOException("the broker is not there")
            return answers[index++]
        }
    }
}
