package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue
import dev.rubentxu.pipeline.v2.domain.step.EXECUTION_LOCATION_CAPABILITY
import dev.rubentxu.pipeline.v2.domain.step.StepCapability
import dev.rubentxu.pipeline.v2.domain.step.StepCapabilityAccess
import dev.rubentxu.pipeline.v2.domain.step.StepHandlerContext
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.dsl.JUnitPublicationPayload
import dev.rubentxu.pipeline.v2.events.ArtifactArchived
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import kotlinx.coroutines.runBlocking
import dev.rubentxu.pipeline.v2.sdk.junit.step.JUnitReportParser
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.reflect.KClass

/**
 * The publication law of `core.junit.publishReports`, measured end-to-end where the law lives.
 *
 * The fixtures are the real shapes the card names: a JVM (Surefire) report, an adversarial
 * Vitest `jest-junit` report, a file with a name NO convention could have guessed (`r.dat`),
 * an invalid XML and an empty directory the glob cannot match. Two halves:
 *  - the verdict law against a faked capture port whose read-back is verified against the
 *    receipt exactly as the production adapter verifies it (required/optional/absent/invalid/
 *    no-match, declared-only expectation and group, and the refusals of receipts the store
 *    cannot answer for);
 *  - the real local publication against the production `ArchiveArtifactsOperationsAdapter`:
 *    verified bytes in the retention store, receipts whose digest is what the store holds,
 *    and the law the publication lives by — the summary is parsed from THE CAPTURE, so a
 *    workspace file rewritten between the capture and the parse cannot alter what was
 *    published.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class CorePublishJUnitReportsStepTest {

    @Test
    fun `archive wire refuses classification it cannot represent`() {
        val input = ArchiveArtifactsInput(artifacts = "reports.bin", publicationClassification = "junit")
        assertThrows(IllegalArgumentException::class.java) { CoreArchiveArtifactsWireCodec.encode(input) }
    }

    @TempDir
    lateinit var tempDir: Path

    private val workspace: Path get() = tempDir.resolve("ws")
    private val controlRoot: Path get() = tempDir.resolve("control")

    private val surefireXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.PublishSpec" tests="3" failures="1" errors="0" skipped="1" time="2.5">
          <testcase name="ok" classname="PublishSpec" time="1.0"/>
          <testcase name="broken" classname="PublishSpec" time="1.0"><failure message="boom">stack</failure></testcase>
          <testcase name="pending" classname="PublishSpec" time="0.0"><skipped/></testcase>
        </testsuite>
    """.trimIndent()

    /** The real shape of a Vitest `jest-junit` reporter: a testsuites wrapper repeating totals. */
    private val vitestXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuites name="vitest tests" tests="2" failures="0" errors="0" time="0.9">
          <testsuite name="src/a.test.ts" timestamp="2026-11-29T00:00:00.000Z" tests="2" failures="0" errors="0" skipped="0" time="0.9">
            <testcase classname="a" name="sums" time="0.4"/>
            <testcase classname="a" name="subtracts" time="0.5"/>
          </testsuite>
        </testsuites>
    """.trimIndent()

    /** A fully green Surefire report: every declared total is present and every case passes. */
    private val greenXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.GreenSpec" tests="2" failures="0" errors="0" skipped="0" time="1.0">
          <testcase name="one" classname="GreenSpec" time="0.5"/>
          <testcase name="two" classname="GreenSpec" time="0.5"/>
        </testsuite>
    """.trimIndent()

    /** A valid report that declares no test at all: evidence of an empty run, not of a passing one. */
    private val zeroXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.ZeroSpec" tests="0" failures="0" errors="0" skipped="0" time="0.0">
        </testsuite>
    """.trimIndent()

    /** A valid report whose totals differ from [surefireXml]: what the workspace holds AFTER the capture. */
    private val rewrittenXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.RewrittenSpec" tests="7" failures="0" errors="0" skipped="0" time="3.0">
          <testcase name="later" classname="RewrittenSpec" time="0.5"/>
        </testsuite>
    """.trimIndent()

    private class RecordingSink : EventSink {
        val appended = mutableListOf<DomainEvent>()
        override fun append(event: DomainEvent) {
            appended.add(event)
        }
        override fun eventsFor(runId: String): Sequence<DomainEvent> = appended.asSequence()
    }

    /**
     * The capture port, faked to the contract the verdict law needs: archive answers with
     * what it is told to answer, and the read-back is verified against the receipt the same
     * way the production adapter verifies it — a regular stored node, of the receipt's size,
     * digesting to the receipt's identity — so a receipt the store cannot vouch for is a
     * typed refusal, never bytes under suspicion.
     */
    private class FakeArchiveOps(
        private val result: ArchiveArtifactsResult,
        private val storeRoot: Path,
    ) : ArchiveArtifactsOperations {
        val inputs = mutableListOf<ArchiveArtifactsInput>()

        /** Every read-back the step asked for, in order: an empty list proves a refusal decided BEFORE the expensive work. */
        val readBacks = mutableListOf<String>()

        override fun archive(input: ArchiveArtifactsInput): ArchiveArtifactsResult {
            inputs += input
            return result
        }

        override fun openCapture(receipt: CaptureReceipt): CapturedBytesResult {
            readBacks += receipt.name.value
            val stored = storeRoot.resolve(receipt.name.value)
            if (!Files.exists(stored, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(stored, LinkOption.NOFOLLOW_LINKS)
            ) {
                return CapturedBytesRefusal("the digest address of '${receipt.name.value}' holds no capture")
            }
            val storedSize = Files.size(stored)
            if (storedSize != receipt.size) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' holds $storedSize bytes, " +
                        "the receipt names ${receipt.size}",
                )
            }
            val digest = Sha256.ofFile(stored)
            if (digest != receipt.blobId.value) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' holds bytes digesting to $digest, " +
                        "the receipt names ${receipt.blobId.value}",
                )
            }
            return CapturedBytes(Files.readAllBytes(stored))
        }
    }

    /**
     * The production adapter, wrapped so the workspace is rewritten ONCE, right after the
     * capture returns and before any read-back: the exact window the capture→parse law
     * must survive.
     */
    private class MutatingAfterCapture(
        private val delegate: ArchiveArtifactsOperations,
        private val mutationRoot: Path,
        private val mutation: (Path) -> Unit,
    ) : ArchiveArtifactsOperations {
        override fun archive(input: ArchiveArtifactsInput): ArchiveArtifactsResult {
            val result = delegate.archive(input)
            mutation(mutationRoot)
            return result
        }

        override fun openCapture(receipt: CaptureReceipt): CapturedBytesResult = delegate.openCapture(receipt)
    }

    /**
     * The production adapter, wrapped so the workspace changes ONCE, right after the
     * step's own selection and before the copy's: the exact window the budget law must
     * survive — the tree the publication selected is not the tree the copy retains.
     */
    private class MutatingBeforeCapture(
        private val delegate: ArchiveArtifactsOperations,
        private val mutationRoot: Path,
        private val mutation: (Path) -> Unit,
    ) : ArchiveArtifactsOperations {
        override fun archive(input: ArchiveArtifactsInput): ArchiveArtifactsResult {
            mutation(mutationRoot)
            return delegate.archive(input)
        }

        override fun openCapture(receipt: CaptureReceipt): CapturedBytesResult = delegate.openCapture(receipt)
    }

    private class Seams(
        private val site: ExecutionLocation,
        private val ops: ArchiveArtifactsOperations,
    ) : StepCapabilityAccess {
        override fun available(): Set<StepCapability> =
            setOf(EXECUTION_LOCATION_CAPABILITY, ARTIFACT_ARCHIVE_OPERATIONS_CAPABILITY)

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(key: StepCapability, type: KClass<T>): T = when (key) {
            EXECUTION_LOCATION_CAPABILITY -> site as T
            ARTIFACT_ARCHIVE_OPERATIONS_CAPABILITY -> ops as T
            else -> throw AssertionError("the step asked for a capability it does not declare: $key")
        }
    }

    /**
     * A receipt the capture port would really answer for the named file: the digest and
     * the size of the bytes the workspace holds under that name, read back the same way
     * the production adapter reads them. A fake that answers with a digest the parsed
     * bytes do not carry is the lie the pairing law refuses, so the fixture cannot tell it.
     */
    private fun receipt(relPath: String) = CaptureReceipt(
        captureId = ArtifactId("capture-$relPath"),
        runId = "run-1",
        stageName = "stage-a",
        name = ArtifactName(relPath),
        blobId = BlobId(Sha256.ofFile(workspace.resolve(relPath))),
        size = Files.size(workspace.resolve(relPath)),
    )

    /** A well-formed receipt carrying an identity of OTHER bytes, for the pairing refusals. */
    private fun receiptNaming(name: String, blobId: BlobId, size: Long) = CaptureReceipt(
        captureId = ArtifactId("capture-$name"),
        runId = "run-1",
        stageName = "stage-a",
        name = ArtifactName(name),
        blobId = blobId,
        size = size,
    )

    private fun execute(
        input: PublishJUnitReportsInput,
        ops: ArchiveArtifactsOperations,
    ): Any = runBlocking {
        Files.createDirectories(workspace)
        CorePublishJUnitReportsStep.definition.handler.execute(
            input,
            StepHandlerContext(
                runId = RunId("run-1"),
                stepIndex = 0,
                capabilities = Seams(
                    site = ExecutionLocation(
                        workspace = WorkspaceLease.Managed(workspace),
                        cwd = workspace,
                    ),
                    ops = ops,
                ),
            ),
        )
    }

    private fun successOps(vararg relPaths: String) = FakeArchiveOps(
        ArchiveArtifactsSuccess(relPaths.map { receipt(it) }),
        workspace,
    )

    /** The context the limits are asked against, with the capture port the verdict reads from. */
    private fun contextWith(ops: ArchiveArtifactsOperations): StepHandlerContext = StepHandlerContext(
        runId = RunId("run-1"),
        stepIndex = 0,
        capabilities = Seams(
            site = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
            ops = ops,
        ),
    )

    /**
     * The retention tree of the stage holds NOTHING: no digest address, no capture record
     * and no visible copy. A refused capture must not leave a publication behind that a
     * consumer could read as an archived one.
     */
    private fun assertNothingRetained() {
        val stageDir = controlRoot.resolve("artefacts/run-1/stage-a")
        if (!Files.isDirectory(stageDir)) return
        val stream = Files.walk(stageDir)
        try {
            val leftovers = stream.filter { Files.isRegularFile(it) }.toList()
            assertTrue(leftovers.isEmpty(), "the refused capture left bytes behind: $leftovers")
        } finally {
            stream.close()
        }
    }

    // ---- AC #1: the producer declares type and format; nothing is guessed from names ----

    @Test
    fun `the declared pattern publishes what it selects whatever the file is named`() {
        Files.createDirectories(workspace.resolve("out"))
        Files.writeString(workspace.resolve("out/r.dat"), surefireXml)
        val ops = successOps("out/r.dat")

        val output = execute(
            PublishJUnitReportsInput(artifacts = "out/r.dat"),
            ops,
        )

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(1, published.receipts.size)
        assertEquals("out/r.dat", published.receipts.single().relPath)
        // The reading is real: the JVM totals reached the output.
        assertEquals(3, published.receipts.single().tests)
        assertEquals(1, published.receipts.single().failures)
        // The capture went through the 339 port with the author's declaration.
        assertEquals(1, ops.inputs.size)
        assertEquals("out/r.dat", ops.inputs.single().artifacts)
        assertEquals(false, ops.inputs.single().allowEmptyArchive)
    }

    @Test
    fun `the refused message names the declared format version and media type`() {
        Files.createDirectories(workspace.resolve("out"))
        Files.writeString(workspace.resolve("out/claim.xml"), "<html><body>not a report</body></html>")
        val ops = successOps("out/claim.xml")

        val output = execute(
            PublishJUnitReportsInput(
                artifacts = "out/*.xml",
                reportFormat = "junit-xml",
                formatVersion = "2",
                mediaType = "text/xml",
            ),
            ops,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(
            failed.message.contains("junit-xml v2") && failed.message.contains("text/xml"),
            "the refusal must echo the producer's declaration, got: ${failed.message}",
        )
        assertTrue(ops.inputs.size == 1, "the capture happens first; the verdict reads the capture")
    }

    // ---- AC #2: publication after failure; required/optional/absent/invalid distinguished ----

    @Test
    fun `a report with failing tests is still published — publication does not depend on the verdict`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/fails.xml"), surefireXml) // failures="1"
        val ops = successOps("r/fails.xml")

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(1, ops.inputs.size)
    }

    // ---- PKH-973: the native Maven verdict — publication first, verdict after, no shell counting ----

    @Test
    fun `failOnFailure publishes every report first and only then fails on the red aggregate`() {
        // The red report is the SECOND file on purpose: a verdict read from the first
        // report alone would call this set green. The capture precedes the verdict, so
        // the failure carries the receipts of the bytes already secured.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), greenXml)
        Files.writeString(workspace.resolve("r/b.xml"), surefireXml) // failures="1"
        val ops = successOps("r/a.xml", "r/b.xml")

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", failOnFailure = true),
            ops,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertEquals(1, ops.inputs.size, "the capture happened before the verdict")
        assertEquals(2, failed.reports.size, "every published report travels with the failure")
        val byPath = failed.reports.associateBy { it.relPath }
        assertEquals(0, byPath.getValue("r/a.xml").failures)
        assertEquals(1, byPath.getValue("r/b.xml").failures)
        assertEquals(
            Sha256.ofFile(workspace.resolve("r/b.xml")),
            byPath.getValue("r/b.xml").sha256,
            "the receipt names the captured bytes by their digest",
        )
        assertTrue(failed.message.contains("1"), failed.message)
    }

    @Test
    fun `failOnFailure accepts a fully green set of several reports`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), greenXml)
        Files.writeString(workspace.resolve("r/b.xml"), vitestXml)
        val ops = successOps("r/a.xml", "r/b.xml")

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", failOnFailure = true),
            ops,
        )

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(2, published.receipts.size)
        assertEquals(4, published.receipts.sumOf { it.tests })
    }

    @Test
    fun `failOnFailure refuses a set that declares no test — no evidence is no green`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/zero.xml"), zeroXml)
        val ops = successOps("r/zero.xml")

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", failOnFailure = true),
            ops,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("no test"), failed.message)
        assertEquals(1, failed.reports.size, "the empty evidence is still published, never hidden")
        assertEquals(0, failed.reports.single().tests)
    }

    @Test
    fun `without failOnFailure a set that declares no test still publishes — the rule is opt-in`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/zero.xml"), zeroXml)
        val ops = successOps("r/zero.xml")

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(0, published.receipts.single().tests)
    }

    @Test
    fun `failOnFailure keeps absent apart from red — optional absent stays absent, required absent still fails`() {
        Files.createDirectories(workspace.resolve("empty-dir"))

        val optional = execute(
            PublishJUnitReportsInput(
                artifacts = "empty-dir/**/*.xml",
                required = false,
                failOnFailure = true,
            ),
            successOps(),
        )
        assertInstanceOf(AbsentOptionalReportsOutput::class.java, optional, "absent is not a red report")

        val required = execute(
            PublishJUnitReportsInput(
                artifacts = "empty-dir/**/*.xml",
                required = true,
                failOnFailure = true,
            ),
            successOps(),
        )
        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, required)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(failed.reports.isEmpty(), "nothing was published, so no receipt is invented")
    }

    @Test
    fun `failOnFailure keeps invalid apart from red — an unreadable report is refused, not counted`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/broken.xml"), "<testsuite tests=\"abc\"")
        val ops = successOps("r/broken.xml")

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", failOnFailure = true),
            ops,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("not valid"), failed.message)
        assertTrue(failed.reports.isEmpty(), "a report never parsed carries no published totals")
    }

    @Test
    fun `equivalent reports under two suites keep two identities — a legit matrix is not collapsed`() {
        // The same bytes staged as unit and as integration are two publications of one
        // matrix leg each: same digest, different path, counted twice by the aggregate.
        // Republished unchanged, the receipts are byte-for-byte the same identity.
        Files.createDirectories(workspace.resolve("unit"))
        Files.createDirectories(workspace.resolve("integration"))
        Files.writeString(workspace.resolve("unit/TEST-Same.xml"), greenXml)
        Files.writeString(workspace.resolve("integration/TEST-Same.xml"), greenXml)

        val first = assertInstanceOf(
            PublishedReportsOutput::class.java,
            execute(
                PublishJUnitReportsInput(artifacts = "**/TEST-*.xml", failOnFailure = true),
                successOps("unit/TEST-Same.xml", "integration/TEST-Same.xml"),
            ),
        )
        assertEquals(2, first.receipts.size)
        assertEquals(
            first.receipts[0].sha256,
            first.receipts[1].sha256,
            "equivalent bytes carry one digest identity",
        )
        assertNotEquals(first.receipts[0].relPath, first.receipts[1].relPath)
        assertEquals(4, first.receipts.sumOf { it.tests }, "both legs count; nothing is collapsed")

        val republished = assertInstanceOf(
            PublishedReportsOutput::class.java,
            execute(
                PublishJUnitReportsInput(artifacts = "**/TEST-*.xml", failOnFailure = true),
                successOps("unit/TEST-Same.xml", "integration/TEST-Same.xml"),
            ),
        )
        assertEquals(first.receipts, republished.receipts, "the same bytes republish under the same identity")
    }

    @Test
    fun `a required publication whose glob matches nothing is not a pass`() {
        Files.createDirectories(workspace.resolve("empty-dir"))
        val ops = successOps()

        val output = execute(PublishJUnitReportsInput(artifacts = "empty-dir/**/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(failed.message.contains("not a pass"), failed.message)
        assertTrue(ops.inputs.isEmpty(), "nothing was matched, so the port must not be asked")
    }

    @Test
    fun `an optional publication says absent — never published`() {
        Files.createDirectories(workspace.resolve("empty-dir"))
        val ops = successOps()

        val output = execute(
            PublishJUnitReportsInput(artifacts = "empty-dir/**/*.xml", required = false),
            ops,
        )

        val absent = assertInstanceOf(AbsentOptionalReportsOutput::class.java, output)
        assertEquals("empty-dir/**/*.xml", absent.artifacts)
        assertTrue(ops.inputs.isEmpty(), "an absent optional publication archives nothing")
    }

    @Test
    fun `invalid XML is a verdict apart from absent, read from the capture`() {
        // The capture precedes the parse: the refusal is a verdict about the CAPTURED
        // bytes, and the capture itself stays — an internal, truthful record of what the
        // run held when it published.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/broken.xml"), "<testsuite tests=\"abc\"")
        val ops = successOps("r/broken.xml")

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("r/broken.xml"), failed.message)
        assertTrue(ops.inputs.size == 1, "the capture happened; the parse refused the captured bytes")
    }

    @Test
    fun `an empty report is refused as invalid, not as absent`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/zero.xml"), "")
        val ops = successOps("r/zero.xml")

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("empty"), failed.message)
    }

    @Test
    fun `a report over the declared cap is refused from the capture's size, before any byte is read`() {
        // The cap is the hard limit the schema documents, and it decides from the SIZE THE
        // STORE read back — before the read-back and the parse. The capture happened; the
        // oversized bytes are never parsed.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(
            workspace.resolve("r/fat.xml"),
            "<!--" + "x".repeat(5 * 1024) + "-->" + surefireXml,
        )
        val ops = successOps("r/fat.xml")

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", maxReportBytes = 4096),
            ops,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(
            failed.message.contains("r/fat.xml") && failed.message.contains("maxReportBytes=4096"),
            "the refusal must name the oversized report and the cap that refused it, got: ${failed.message}",
        )
        assertTrue(ops.inputs.size == 1, "the capture happened; the cap refused the captured size")
    }

    @Test
    fun `a report of exactly maxReportBytes is parsed — the cap is over, not at, the cap`() {
        // The cap is inclusive on the report side: a valid report of EXACTLY the declared
        // cap is a report the parser will read. This boundary is the law, not an accident
        // of the comparison.
        Files.createDirectories(workspace.resolve("r"))
        // The padding sits between the declaration and the root: a comment BEFORE the
        // declaration is not XML a parser may accept, and this row is about the cap, not
        // about a malformed document.
        val declaration = surefireXml.substringBefore("\n")
        val rest = surefireXml.substringAfter("\n")
        val pad = 4096 - surefireXml.length - 8 // the seam the split dropped plus "\n<!--"+"-->"+"\n"
        val exact = declaration + "\n<!--" + "x".repeat(pad) + "-->\n" + rest
        assertEquals(4096, exact.length)
        Files.writeString(workspace.resolve("r/exact.xml"), exact)

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", maxReportBytes = 4096),
            successOps("r/exact.xml"),
        )

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(4096L, published.receipts.single().sizeBytes)
        assertEquals(3, published.receipts.single().tests)
    }

    // ---- AC #3: expectation and group are declared-only; no-match never passes ----

    @Test
    fun `a declared expected count decides, an undeclared one invents no rule`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.writeString(workspace.resolve("r/b.xml"), vitestXml)

        val without = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), successOps("r/a.xml", "r/b.xml"))
        assertInstanceOf(PublishedReportsOutput::class.java, without)

        val mismatch = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", expectedCount = 5),
            successOps(),
        )
        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, mismatch)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(failed.message.contains("expected 5"), failed.message)

        val exact = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", expectedCount = 2, expectedGroup = "unit"),
            successOps("r/a.xml", "r/b.xml"),
        )
        assertEquals("unit", assertInstanceOf(PublishedReportsOutput::class.java, exact).group)
    }

    @Test
    fun `a selection that shrank before the capture diverges typed — never a silent wrong count`() {
        // The step's preflight glob and the port's own glob select a LIVE tree at two
        // moments: two files were selected and promised, the capture answers for one. The
        // divergence is a typed SCRIPT failure naming both counts, decided before any byte
        // is read back.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.writeString(workspace.resolve("r/b.xml"), vitestXml)
        val ops = successOps("r/a.xml")

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml", expectedCount = 2), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(
            failed.message.contains("expected 2") && failed.message.contains("answered 1"),
            "the divergence names the promised count and the captured one, got: ${failed.message}",
        )
        assertEquals(0, ops.readBacks.size, "the set divergence decides before the first read-back")
    }

    @Test
    fun `a capture that answered for more than was selected fails as a set, reading nothing back`() {
        // The other side of the same law: one file selected and promised, the capture answers
        // two receipts. The publication refuses the WHOLE set — it never reads back the
        // receipts it will not answer for, and the ghost bytes never reach the store.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                listOf(
                    receipt("r/a.xml"),
                    receiptNaming("r/extra.xml", BlobId("0".repeat(64)), 1L),
                ),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml", expectedCount = 1), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.SCRIPT, failed.failureKind)
        assertTrue(
            failed.message.contains("expected 1") && failed.message.contains("answered 2"),
            "the divergence names the promised count and the captured one, got: ${failed.message}",
        )
        assertEquals(0, ops.readBacks.size, "the refusal is the whole set, not a partial publication")
    }

    @Test
    fun `the published set is exactly the receipts the capture answered for`() {
        // Undeclared expectation: no count is invented and none is subtracted — what travels
        // into PUBLISHED is the receipt set, no more and no less.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.writeString(workspace.resolve("r/b.xml"), vitestXml)

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), successOps("r/a.xml"))

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(1, published.receipts.size)
        assertEquals("r/a.xml", published.receipts.single().relPath)
    }

    @Test
    fun `a set over the entries ceiling is refused before any read-back`() {
        // A runaway pattern matched into the capture buys zero read-backs and zero parses:
        // the ceiling on entries per publication decides from the receipt COUNT alone.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val ghosts = (1..CorePublishJUnitReportsStep.MAX_PUBLISHED_REPORTS + 1).map {
            receiptNaming("g/ghost-$it.xml", BlobId("0".repeat(64)), 1L)
        }
        val ops = FakeArchiveOps(ArchiveArtifactsSuccess(ghosts), workspace)

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(
            failed.message.contains((CorePublishJUnitReportsStep.MAX_PUBLISHED_REPORTS + 1).toString()) &&
                failed.message.contains(CorePublishJUnitReportsStep.MAX_PUBLISHED_REPORTS.toString()),
            "the refusal names the captured count and the ceiling that refused it, got: ${failed.message}",
        )
        assertEquals(0, ops.readBacks.size, "the entries ceiling decides before the first byte leaves the store")
    }

    @Test
    fun `a set over the aggregate byte ceiling is refused before any read-back`() {
        // Every receipt fits its own per-report cap and the set fits the entries cap, yet the
        // AGGREGATE of the promised sizes is over the ceiling — the sum the read-backs would
        // pay, refused from the receipt sizes before any of them is read.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val perReport = 9L * 1024L * 1024L
        val count = 500
        val ghosts = (1..count).map { receiptNaming("g/ghost-$it.xml", BlobId("0".repeat(64)), perReport) }
        val ops = FakeArchiveOps(ArchiveArtifactsSuccess(ghosts), workspace)

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(
            failed.message.contains((perReport * count).toString()),
            "the refusal names the aggregate the set carries, got: ${failed.message}",
        )
        assertEquals(0, ops.readBacks.size, "the aggregate ceiling decides before the first byte leaves the store")
    }

    @Test
    fun `a selection at the exact published reports limit succeeds while excess stops before archiving`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.writeString(workspace.resolve("r/b.xml"), vitestXml)
        val context = StepHandlerContext(
            runId = RunId("run-1"),
            stepIndex = 0,
            capabilities = Seams(
                site = ExecutionLocation(
                    workspace = WorkspaceLease.Managed(workspace),
                    cwd = workspace,
                ),
                ops = successOps("r/a.xml", "r/b.xml"),
            ),
        )

        val exact = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = context,
            maxPublishedReports = 2,
        )
        assertEquals(2, assertInstanceOf(PublishedReportsOutput::class.java, exact).receipts.size)

        Files.writeString(workspace.resolve("r/c.xml"), surefireXml)
        Files.writeString(workspace.resolve("r/d.xml"), vitestXml)
        val excessOps = successOps("r/a.xml", "r/b.xml", "r/c.xml", "r/d.xml")
        val excessCtx = StepHandlerContext(
            runId = RunId("run-1"),
            stepIndex = 0,
            capabilities = Seams(
                site = ExecutionLocation(
                    workspace = WorkspaceLease.Managed(workspace),
                    cwd = workspace,
                ),
                ops = excessOps,
            ),
        )

        val refused = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = excessCtx,
            maxPublishedReports = 2,
        )
        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, refused)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("ceiling of 2"), failed.message)
        assertTrue(excessOps.inputs.isEmpty(), "excess selection must stop before invoking the capture port")
    }

    @Test
    fun `an unreadable directory during JUnit selection fails as infrastructure even when optional`() {
        val locked = Files.createDirectories(workspace.resolve("locked"))
        Files.writeString(locked.resolve("a.xml"), surefireXml)
        assertTrue(locked.toFile().setExecutable(false) && locked.toFile().setReadable(false))
        try {
            val ops = successOps()
            val output = execute(
                PublishJUnitReportsInput(artifacts = "locked/*.xml", required = false),
                ops,
            )

            val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
            assertEquals(FailureKind.INFRASTRUCTURE, failed.failureKind)
            assertTrue(failed.message.contains(locked.toString()), failed.message)
            assertTrue(ops.inputs.isEmpty(), "an unreadable directory must not invoke the capture port")
        } finally {
            locked.toFile().setReadable(true)
            locked.toFile().setExecutable(true)
        }
    }

    @Test
    fun `overflowing aggregate receipt sizes are refused before any read-back`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val huge = (Long.MAX_VALUE / 2L) + 10L
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                listOf(
                    receiptNaming("g/huge-1.xml", BlobId("0".repeat(64)), huge),
                    receiptNaming("g/huge-2.xml", BlobId("1".repeat(64)), huge),
                ),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("more than"), failed.message)
        assertTrue(failed.message.contains("aggregate ceiling"), failed.message)
        assertEquals(0, ops.readBacks.size)
    }

    @Test
    fun `a capture whose total is the largest representable one is refused naming the total it holds`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                listOf(receiptNaming("g/huge.xml", BlobId("0".repeat(64)), Long.MAX_VALUE)),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains(Long.MAX_VALUE.toString()), failed.message)
        assertEquals(0, ops.readBacks.size)
    }

    @Test
    fun `a budget of zero reports and a budget of zero bytes are limits and not crashes`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)

        val noReports = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = contextWith(successOps()),
            maxPublishedReports = 0,
        )
        val refusedByCount = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, noReports)
        assertEquals(FailureKind.USER, refusedByCount.failureKind)
        assertTrue(refusedByCount.message.contains("ceiling of 0"), refusedByCount.message)

        val noBytes = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = contextWith(successOps("r/a.xml")),
            maxTotalPublishedBytes = 0L,
        )
        val refusedByBytes = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, noBytes)
        assertEquals(FailureKind.USER, refusedByBytes.failureKind)
        assertTrue(refusedByBytes.message.contains("aggregate ceiling"), refusedByBytes.message)

        assertThrows(IllegalArgumentException::class.java) {
            CorePublishJUnitReportsStep.executeWithLimits(
                input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
                ctx = contextWith(successOps()),
                maxPublishedReports = -1,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CorePublishJUnitReportsStep.executeWithLimits(
                input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
                ctx = contextWith(successOps()),
                maxTotalPublishedBytes = -1L,
            )
        }
    }

    @Test
    fun `a set at the exact aggregate byte ceiling is published while one byte over is refused before read-back`() {
        Files.createDirectories(workspace.resolve("r"))
        val fileA = workspace.resolve("r/a.xml")
        val fileB = workspace.resolve("r/b.xml")
        Files.writeString(fileA, surefireXml)
        Files.writeString(fileB, vitestXml)
        val exactTotal = Files.size(fileA) + Files.size(fileB)

        val exactOps = successOps("r/a.xml", "r/b.xml")
        val exactCtx = StepHandlerContext(
            runId = RunId("run-1"),
            stepIndex = 0,
            capabilities = Seams(
                site = ExecutionLocation(
                    workspace = WorkspaceLease.Managed(workspace),
                    cwd = workspace,
                ),
                ops = exactOps,
            ),
        )
        val exact = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = exactCtx,
            maxTotalPublishedBytes = exactTotal,
        )
        val published = assertInstanceOf(PublishedReportsOutput::class.java, exact)
        assertEquals(2, published.receipts.size)
        assertEquals(exactTotal, published.receipts.sumOf { it.sizeBytes })

        val overOps = successOps("r/a.xml", "r/b.xml")
        val overCtx = StepHandlerContext(
            runId = RunId("run-1"),
            stepIndex = 0,
            capabilities = Seams(
                site = ExecutionLocation(
                    workspace = WorkspaceLease.Managed(workspace),
                    cwd = workspace,
                ),
                ops = overOps,
            ),
        )
        val over = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = overCtx,
            maxTotalPublishedBytes = exactTotal - 1L,
        )
        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, over)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("aggregate ceiling"), failed.message)
        assertEquals(0, overOps.readBacks.size)
    }

    @Test
    fun `an optional publication with a declared expectation still fails on no-match`() {
        Files.createDirectories(workspace.resolve("empty-dir"))
        val output = execute(
            PublishJUnitReportsInput(
                artifacts = "empty-dir/**/*.xml",
                required = false,
                expectedCount = 2,
            ),
            successOps(),
        )
        assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
    }

    @Test
    fun `the group is a carried label and never a forced policy`() {
        Files.createDirectories(workspace.resolve("r"))
        // A report whose tests FAILED: the group label must not turn that into a failure of
        // the publication, because no build policy is implied by declaring a group.
        Files.writeString(workspace.resolve("r/failing.xml"), surefireXml)

        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml", expectedGroup = "e2e"),
            successOps("r/failing.xml"),
        )

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals("e2e", published.group)
        assertEquals(
            dev.rubentxu.pipeline.v2.domain.StepOutcome.Success,
            published.outcome,
        )
    }

    @Test
    fun `a receipt whose bytes the store cannot answer fails — never a publication`() {
        // The publication is built FROM the capture: a receipt the store cannot vouch for
        // — an address that holds nothing the receipt names — is an ENGINE failure that
        // names the receipt, never a summary about bytes nobody can produce.
        Files.createDirectories(workspace.resolve("out"))
        Files.writeString(workspace.resolve("out/r.dat"), surefireXml)
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                listOf(
                    receiptNaming(
                        "ghost/absent.xml",
                        BlobId(Sha256.ofText(surefireXml)),
                        surefireXml.length.toLong(),
                    ),
                ),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "out/r.dat"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.ENGINE, failed.failureKind)
        assertTrue(
            failed.message.contains("ghost/absent.xml"),
            "the failure must name the receipt the store cannot answer, got: ${failed.message}",
        )
    }

    @Test
    fun `a capture that answers without receipts is never published`() {
        // A success naming no receipt would publish "PUBLISHED" about nothing: the capture
        // is the authority, and a capture without receipts names no bytes at all.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val output = execute(
            PublishJUnitReportsInput(artifacts = "r/*.xml"),
            FakeArchiveOps(ArchiveArtifactsSuccess(emptyList()), workspace),
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.ENGINE, failed.failureKind)
    }

    @Test
    fun `a receipt naming a size the captured bytes do not occupy is never published`() {
        // The read-back verifies the SIZE the receipt names before any byte leaves the
        // store: a receipt whose size lies about its own capture is the failure.
        Files.createDirectories(workspace.resolve("out"))
        Files.writeString(workspace.resolve("out/r.dat"), surefireXml)
        val wrongSize = surefireXml.length.toLong() + 5L
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                listOf(
                    receiptNaming(
                        "out/r.dat",
                        BlobId(Sha256.ofFile(workspace.resolve("out/r.dat"))),
                        wrongSize,
                    ),
                ),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "out/r.dat"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.ENGINE, failed.failureKind)
        assertTrue(
            failed.message.contains(wrongSize.toString()),
            "the refusal must name the size the receipt wrongly carried, got: ${failed.message}",
        )
    }

    @Test
    fun `a receipt naming bytes the captured report does not carry is never published`() {
        // The receipt's digest must be the identity of the bytes the read-back verifies:
        // a receipt whose digest names other bytes — a diverged capture, a raced source —
        // is the failure, never a published digest the report cannot vouch for.
        Files.createDirectories(workspace.resolve("out"))
        Files.writeString(workspace.resolve("out/r.dat"), surefireXml)
        val otherBytes = BlobId(Sha256.ofText("bytes-the-step-never-parsed"))
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                listOf(receiptNaming("out/r.dat", otherBytes, surefireXml.length.toLong())),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "out/r.dat"), ops)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.ENGINE, failed.failureKind)
        assertTrue(
            failed.message.contains("out/r.dat"),
            "the refusal must name the report whose receipt diverged, got: ${failed.message}",
        )
        assertTrue(
            failed.message.contains(otherBytes.value),
            "the refusal must name the digest the receipt wrongly carried, got: ${failed.message}",
        )
    }

    @Test
    fun `the published summary corresponds exactly to the captured bytes — a report changed after its capture does not alter it`() {
        // THE LAW, and the window it survives: the workspace report is rewritten AFTER the
        // capture returns and BEFORE any read-back. The publication declares the capture's
        // totals, the capture's digest and the capture's size; the live file now holds
        // different bytes and nothing published describes them.
        Files.createDirectories(workspace.resolve("build/test-results"))
        Files.createDirectories(controlRoot)
        val liveFile = workspace.resolve("build/test-results/jvm.xml")
        Files.writeString(liveFile, surefireXml)
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )
        val ops = MutatingAfterCapture(adapter, workspace) { root ->
            Files.writeString(root.resolve("build/test-results/jvm.xml"), rewrittenXml)
        }

        val output = execute(PublishJUnitReportsInput(artifacts = "build/test-results/**/*.xml"), ops)

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        val report = published.receipts.single()
        assertEquals(3, report.tests, "the published totals are the CAPTURE's")
        assertEquals(1, report.failures)
        assertEquals(1, report.skipped)
        // The published digest names the captured bytes, and those bytes carry the summary:
        val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(report.sha256)
        assertTrue(Files.isRegularFile(blob), "the published digest is an address the store holds")
        assertEquals(report.sizeBytes, Files.size(blob), "the published size is the captured size")
        val capturedSummary = JUnitReportParser.parse(Files.newInputStream(blob), "blob")
        assertEquals(report.tests, capturedSummary.tests, "the summary is the parse of the published bytes")
        assertEquals(report.failures, capturedSummary.failures)
        assertEquals(report.skipped, capturedSummary.skipped)
        // And the live file holds DIFFERENT bytes the publication ignores:
        assertNotEquals(report.sha256, Sha256.ofFile(liveFile), "the rewritten workspace bytes are not what was published")
        assertEquals(surefireXml.length.toLong(), report.sizeBytes, "the published size is the capture's size")
    }

    @Test
    fun `a symlink planted over the report after its capture never reaches the publication`() {
        // The TOCTOU vector the filesystem-symlink audit names: the live report is not
        // rewritten but REPLACED BY A LINK pointing at another whole report between the
        // capture and the read-back. An opening that follows links would publish the
        // target's totals while the receipt's digest names the capture's bytes — a
        // summary about bytes no digest vouches for. The publication must survive the
        // swap noticing nothing: every fact it declares describes the captured bytes.
        Files.createDirectories(workspace.resolve("build/test-results"))
        Files.createDirectories(controlRoot)
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val otherReport = outside.resolve("other.xml")
        Files.writeString(otherReport, vitestXml)
        val liveFile = workspace.resolve("build/test-results/jvm.xml")
        Files.writeString(liveFile, surefireXml)
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = RecordingSink(),
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )
        val ops = MutatingAfterCapture(adapter, workspace) { root ->
            val victim = root.resolve("build/test-results/jvm.xml")
            Files.delete(victim)
            Files.createSymbolicLink(victim, otherReport)
        }

        val output = execute(PublishJUnitReportsInput(artifacts = "build/test-results/**/*.xml"), ops)

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        val report = published.receipts.single()
        // The link target holds a 2-test report; the capture holds the 3-test one.
        assertEquals(3, report.tests, "the published totals are the capture's, never the swapped link's target")
        assertEquals(1, report.failures)
        assertEquals(1, report.skipped)
        assertEquals(surefireXml.length.toLong(), report.sizeBytes)
        val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(report.sha256)
        val capturedSummary = JUnitReportParser.parse(Files.newInputStream(blob), "blob")
        assertEquals(report.tests, capturedSummary.tests, "the summary is the parse of the published bytes")
        assertEquals(report.failures, capturedSummary.failures)
        assertEquals(report.skipped, capturedSummary.skipped)
        // The live path is a link NOW, pointing at bytes the publication refused to describe:
        assertTrue(Files.isSymbolicLink(liveFile), "the swap itself happened inside the measured window")
        assertNotEquals(report.sha256, Sha256.ofFile(liveFile), "the link target's bytes are not what was published")
    }

    @Test
    fun `a live rewrite racing the publication never mixes the published summary`() {
        // The race certification, free-running: a real thread flips the live report
        // between WHOLE versions (atomic renames, so the file is never half-written)
        // while the publication runs — no forced window. The law holds for EVERY
        // interleaving: a success publishes totals that are the parse of the very
        // bytes its own digest names at its own size, and a capture interrupted by
        // the race is a typed refusal, never a silent one. The margin this law needs
        // is a machine that lets one attempt finish between two flips, and the clock
        // it reads is the outcome itself: an attempt publishes or it refuses. When
        // the machine is so saturated that NOTHING published, the row aborts —
        // NOT_MEASURED is not a green, and a run that never exercised the law
        // certifies nothing.
        Files.createDirectories(workspace.resolve("build/test-results"))
        Files.createDirectories(controlRoot)
        val liveFile = workspace.resolve("build/test-results/jvm.xml")
        Files.writeString(liveFile, surefireXml)
        val wholeVersions = listOf(surefireXml, rewrittenXml, vitestXml)
        val flipStop = AtomicBoolean(false)
        val flipper = Thread {
            var i = 0
            val staged = workspace.resolve("build/test-results/.flip.tmp")
            while (!flipStop.get()) {
                Files.writeString(staged, wholeVersions[i % wholeVersions.size])
                Files.move(staged, liveFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                i++
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000)
            }
        }.also(Thread::start)
        var publishedAttempts = 0
        try {
            repeat(12) { attempt ->
                val ops = ArchiveArtifactsOperationsAdapter(
                    runIdString = "run-1",
                    stageIdentity = StageIdentity(name = "stage-a", index = 0),
                    controlDirRoot = controlRoot,
                    eventSink = RecordingSink(),
                    executionLocation = ExecutionLocation(
                        workspace = WorkspaceLease.Managed(workspace),
                        cwd = workspace,
                    ),
                )
                when (val output = execute(PublishJUnitReportsInput(artifacts = "build/test-results/**/*.xml"), ops)) {
                    is PublishedReportsOutput -> {
                        publishedAttempts++
                        val report = output.receipts.single()
                        val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(report.sha256)
                        assertEquals(report.sizeBytes, Files.size(blob), "attempt $attempt: the published size is the stored size")
                        assertEquals(report.sha256, Sha256.ofFile(blob), "attempt $attempt: the published digest names the stored bytes")
                        val stored = JUnitReportParser.parse(Files.newInputStream(blob), "blob")
                        assertEquals(stored.tests, report.tests, "attempt $attempt: the published totals are the parse of the published bytes")
                        assertEquals(stored.failures, report.failures)
                        assertEquals(stored.skipped, report.skipped)
                    }
                    else -> {
                        val failed = assertInstanceOf(
                            PublishJUnitReportsFailureOutput::class.java,
                            output,
                            "attempt $attempt: a publication interrupted by the race fails typed, never silently",
                        )
                        assertNotNull(failed.message)
                    }
                }
            }
        } finally {
            flipStop.set(true)
            flipper.join(10_000)
        }
        if (publishedAttempts == 0) {
            Assumptions.abort<Any>(
                "the rewriter left no attempt room to publish: on this saturated machine the law had no " +
                    "margin to be exercised — the row measures nothing and is repaid on a free machine",
            )
        }
    }

    // ---- AC #4: wire compatibility, registry presence, real local publication ----

    @Test
    fun `the DSL façade and the codec are one format — the payload decodes to the declaration`() {
        val input = PublishJUnitReportsInput(
            artifacts = "out/*.dat",
            reportFormat = "junit-xml",
            formatVersion = "2",
            mediaType = "text/xml",
            required = false,
            expectedCount = 4,
            expectedGroup = "unit",
            archiveName = "junit-unit",
            maxReportBytes = 4096,
        )
        val fromFacade = JUnitPublicationPayload.encode(
            artifacts = input.artifacts,
            reportFormat = input.reportFormat,
            formatVersion = input.formatVersion,
            mediaType = input.mediaType,
            required = input.required,
            expectedCount = input.expectedCount,
            expectedGroup = input.expectedGroup,
            archiveName = input.archiveName,
            maxReportBytes = input.maxReportBytes,
        )

        assertEquals(CorePublishJUnitReportsWireCodec.encode(input), fromFacade)
        assertEquals(input, CorePublishJUnitReportsWireCodec.decode(fromFacade))
        assertEquals(PluginStepId("core.junit.publishReports"), JUnitPublicationPayload.STEP_KEY)
    }

    @Test
    fun `the defaults of the codec decode an absent-field payload to the declared format`() {
        val decoded = CorePublishJUnitReportsWireCodec.decode(
            EncodedStepValue("""{"kind":"junitPublish","artifacts":"r/*.xml"}"""),
        )
        assertEquals("junit-xml", decoded.reportFormat)
        assertEquals("1", decoded.formatVersion)
        assertEquals("application/xml", decoded.mediaType)
        assertTrue(decoded.required, "an absent required means REQUIRED, never a silent pass")
        assertNull(decoded.expectedCount)
        assertNull(decoded.expectedGroup)
    }

    @Test
    fun `declaring a format the step cannot verify is refused when decoding, never parsed`() {
        // Fail-closed: a producer cannot claim testng-xml and get junit-xml verdicts. The
        // refusal happens at decode — before the handler sees a file — and names the format
        // the author declared, because the claim itself is the defect.
        val error = assertThrows(IllegalArgumentException::class.java) {
            CorePublishJUnitReportsWireCodec.decode(
                EncodedStepValue("""{"kind":"junitPublish","artifacts":"r/*.xml","reportFormat":"testng-xml"}"""),
            )
        }
        assertTrue(
            error.message!!.contains("testng-xml"),
            "the refusal must name the declared format, got: ${error.message}",
        )
    }

    @Test
    fun `the declared residue of a committed batch travels with the publication`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/ok.xml"), surefireXml)
        val pending = tempDir.resolve("control").resolve(".backup-left-behind")
        val ops = FakeArchiveOps(
            ArchiveArtifactsSuccess(
                files = listOf(receipt("r/ok.xml")),
                pendingCleanup = listOf(pending),
                cleanupCause = java.io.IOException("the store went away"),
            ),
            workspace,
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), ops)

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(
            listOf(pending.toString()),
            published.pendingCleanup,
            "the declared residue travels with the publication instead of being dropped",
        )
    }

    @Test
    fun `the output codec carries every publication form through a round-trip`() {
        // The scripted form decodes this codec's text to hand the value back to the script, so
        // every fact of the three forms must survive encode→decode: a renamed output key dies
        // here and not silently in the consumer.
        val codec = CorePublishJUnitReportsStep.definition.contract.outputCodec

        val published = PublishedReportsOutput(
            group = "unit",
            receipts = listOf(
                PublishedReport(
                    relPath = "out/r.dat", sha256 = "café\"ded\\beef", sizeBytes = 512L,
                    tests = 3, failures = 1, errors = 2, skipped = 4,
                ),
                PublishedReport(
                    relPath = "out/otro.xml", sha256 = "def456", sizeBytes = 1L,
                    tests = 0, failures = 0, errors = 0, skipped = 0,
                ),
            ),
            pendingCleanup = listOf(".backup-1"),
        )
        assertEquals(published, codec.decode(codec.encode(published)))
        // A payload written before the field existed declares no leftovers, never invented ones.
        val legacy = assertInstanceOf(
            PublishedReportsOutput::class.java,
            codec.decode(
                EncodedStepValue(
                    """{"kind":"junitPublish","status":"PUBLISHED","group":"unit","reports":[]}""",
                ),
            ),
        )
        assertEquals(emptyList<String>(), legacy.pendingCleanup)

        val absent = AbsentOptionalReportsOutput(artifacts = "r/**/*.xml", group = null)
        assertEquals(absent, codec.decode(codec.encode(absent)))

        val failed = PublishJUnitReportsFailureOutput(FailureKind.USER, "no es válido \"junit-xml\"")
        assertEquals(failed, codec.decode(codec.encode(failed)))
    }

    @Test
    fun `a red verdict travels with its receipts — and a legacy failure decodes with none`() {
        // PKH-973: the verdict-after-publication failure is still the FAILED form, now
        // carrying the receipts it published. A payload written before the field existed
        // declares no receipts, never invented ones — the old consumers keep reading.
        val codec = CorePublishJUnitReportsStep.definition.contract.outputCodec
        val red = PublishJUnitReportsFailureOutput(
            failureKind = FailureKind.USER,
            message = "the published reports declare 1 failed test(s)",
            reports = listOf(
                PublishedReport(
                    relPath = "r/b.xml", sha256 = "abc123", sizeBytes = 512L,
                    tests = 3, failures = 1, errors = 0, skipped = 1,
                ),
            ),
        )
        assertEquals(red, codec.decode(codec.encode(red)))

        val legacy = assertInstanceOf(
            PublishJUnitReportsFailureOutput::class.java,
            codec.decode(
                EncodedStepValue(
                    """{"kind":"junitPublish","status":"FAILED","failureKind":"USER","message":"boom"}""",
                ),
            ),
        )
        assertEquals(FailureKind.USER, legacy.failureKind)
        assertTrue(legacy.reports.isEmpty())
    }

    @Test
    fun `failOnFailure rides the wire only when declared — legacy payloads decode to the standing default`() {
        val declared = CorePublishJUnitReportsWireCodec.decode(
            JUnitPublicationPayload.encode(artifacts = "r/*.xml", failOnFailure = true),
        )
        assertTrue(declared.failOnFailure)

        val standing = JUnitPublicationPayload.encode(artifacts = "r/*.xml")
        assertNull(Regex("\"failOnFailure\"").find(standing.value), "the default declaration keeps its standing bytes")
        assertEquals(false, CorePublishJUnitReportsWireCodec.decode(standing).failOnFailure)

        val legacy = """{"kind":"junitPublish","artifacts":"r/*.xml","reportFormat":"junit-xml",""" +
            """"formatVersion":"1","mediaType":"application/xml","required":true,"maxReportBytes":10485760}"""
        assertEquals(false, CorePublishJUnitReportsWireCodec.decode(EncodedStepValue(legacy)).failOnFailure)
    }

    @Test
    fun `with the real capture port a red set is archived before the verdict fails it`() {
        // AC PKH-973 #1 at the real seam: the bytes are in the retention store and the
        // ArtifactArchived event already told the truth when the verdict lands — a red
        // suite is published first and FAILURE second, never the other way round.
        Files.createDirectories(workspace.resolve("target/surefire-reports"))
        Files.createDirectories(controlRoot)
        Files.writeString(workspace.resolve("target/surefire-reports/TEST-Green.xml"), greenXml)
        Files.writeString(workspace.resolve("target/surefire-reports/TEST-Red.xml"), surefireXml)
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "unit", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )

        val output = execute(
            PublishJUnitReportsInput(
                artifacts = "target/surefire-reports/TEST-*.xml",
                failOnFailure = true,
            ),
            adapter,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertEquals(2, failed.reports.size)
        assertEquals(1, sink.appended.filterIsInstance<ArtifactArchived>().size, "the capture preceded the verdict")
        val retention = controlRoot.resolve("artefacts/run-1/unit/_blobs")
        assertTrue(Files.list(retention).use { it.findAny().isPresent }, "the red report's bytes stay published")
    }

    @Test
    fun `archiveArtifacts keeps its own wire format unchanged — existing clients are compatible`() {
        val legacy = """{"kind":"archiveArtifacts","artifacts":"build/**/*.jar","allowEmptyArchive":false,"excludes":"","fingerprint":false}"""
        val decoded = CoreArchiveArtifactsWireCodec.decode(EncodedStepValue(legacy))

        assertEquals("build/**/*.jar", decoded.artifacts)
        assertNull(decoded.name, "the legacy bytes carry no name")
        assertEquals(legacy, CoreArchiveArtifactsWireCodec.encode(decoded).value)
    }

    @Test
    fun `the step is registered in the production core registry`() {
        assertNotNull(CoreStepRegistryFactory.registry().definition(CorePublishJUnitReportsStep.KEY))
    }

    @Test
    fun `real local publication — the summary is the parse of the captured bytes the digest names`() {
        Files.createDirectories(workspace.resolve("build/test-results"))
        Files.createDirectories(controlRoot)
        Files.writeString(workspace.resolve("build/test-results/jvm.xml"), surefireXml)
        Files.writeString(workspace.resolve("build/test-results/vitest.junit.xml"), vitestXml)
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "build/test-results/**/*.xml"), adapter)

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(listOf("build/test-results/jvm.xml", "build/test-results/vitest.junit.xml"), published.receipts.map { it.relPath })
        for (report in published.receipts) {
            // The published digest is the address of the write-once capture, and the parse
            // of exactly those bytes is the summary the publication declares:
            val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(report.sha256)
            assertTrue(Files.isRegularFile(blob), "the published digest must be a capture address: $blob")
            assertEquals(report.sizeBytes, Files.size(blob), "the published size is the captured size")
            val capturedSummary = JUnitReportParser.parse(Files.newInputStream(blob), report.relPath)
            assertEquals(report.tests, capturedSummary.tests)
            assertEquals(report.failures, capturedSummary.failures)
            assertEquals(report.errors, capturedSummary.errors)
            assertEquals(report.skipped, capturedSummary.skipped)
        }
        assertTrue(sink.appended.filterIsInstance<ArtifactArchived>().size == 1, "one success event for one publication")
        assertEquals("junit", sink.appended.filterIsInstance<ArtifactArchived>().single().publication?.classification)
    }

    @Test
    fun `a Vitest-shaped report publishes with its real totals`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/vitest.junit.xml"), vitestXml)

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), successOps("r/vitest.junit.xml"))

        val published = assertInstanceOf(PublishedReportsOutput::class.java, output)
        assertEquals(2, published.receipts.single().tests)
        assertEquals(0, published.receipts.single().failures)
    }

    @Test
    fun `an invalid report fails the publication after its capture, and the event tells the truth`() {
        // The capture precedes the parse: an invalid report is a USER failure ABOUT the
        // captured bytes, and the capture event the adapter emitted stays truthful — the
        // bytes really were secured, whatever the publication then refused to declare.
        Files.createDirectories(workspace.resolve("r"))
        Files.createDirectories(controlRoot)
        Files.writeString(workspace.resolve("r/good.xml"), vitestXml)
        Files.writeString(workspace.resolve("r/bad.xml"), "<testsuite tests=\"1\" failures=\"x\"/>")
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )

        val output = execute(PublishJUnitReportsInput(artifacts = "r/*.xml"), adapter)

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, output)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("r/bad.xml"), failed.message)
        assertEquals(1, sink.appended.filterIsInstance<ArtifactArchived>().size, "the capture happened before the parse")
        val retention = controlRoot.resolve("artefacts/run-1/stage-a/_blobs")
        assertTrue(Files.list(retention).use { it.findAny().isPresent }, "the captured bytes are the ones the parse refused")
    }

    // ---- the budget belongs to the copy that retains the bytes ----
    //
    // The publication's ceilings are not a preflight: the operation that copies is the
    // one that retains the bytes, so it is the one that consumes them. These rows are
    // measured against the PRODUCTION adapter, over the window where the tree changes
    // between the step's own selection and the copy's — the window in which the copy
    // used to take more than the publication allowed, and to keep it.

    @Test
    fun `the publication hands its budget to the copy that retains the bytes`() {
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        val ops = successOps("r/a.xml")

        CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = contextWith(ops),
            maxPublishedReports = 7,
            maxTotalPublishedBytes = 4096L,
        )

        val limits = ops.inputs.single().captureLimits
        assertEquals(
            ArchiveCaptureLimits(
                maxFiles = 7,
                maxTotalBytes = 4096L,
                maxFileBytes = PublishJUnitReportsInput.DEFAULT_MAX_REPORT_BYTES,
            ),
            limits,
            "the copy must receive the budget of the publication that owns the capture",
        )
    }

    @Test
    fun `a set that grew between the selection and the capture is refused by the copy, and nothing of it is retained`() {
        // THE LAW, and the window it survives: the tree grows AFTER the step's selection
        // and BEFORE the copy's own. The selection passed; the copy is the owner of the
        // budget, so the copy refuses the set that no longer fits — and retains nothing
        // of it: no bytes, no capture record, and no archive announcing it.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.createDirectories(controlRoot)
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )
        val ops = MutatingBeforeCapture(adapter, workspace) { root ->
            Files.writeString(root.resolve("r/b.xml"), vitestXml)
        }

        val refused = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = contextWith(ops),
            maxPublishedReports = 1,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, refused)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("ceiling of 1"), failed.message)
        assertTrue(
            failed.message.contains("capture failed"),
            "the refusal must come from the copy that retains the bytes, got: ${failed.message}",
        )
        assertNothingRetained()
        assertTrue(
            sink.appended.none { it is ArtifactArchived },
            "a refused publication must not be announced as archived",
        )
    }

    @Test
    fun `a report that grew between the selection and the capture is refused by the copy's byte budget, and what the copy took is taken back`() {
        // The same window, measured in BYTES: the first report fits the ceiling and is
        // retained; the second one grows past what is left before the copy reads it. The
        // copy refuses — and takes back the bytes it had already retained, so no
        // publication survives that looks like a success.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.createDirectories(controlRoot)
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )
        val ceiling = surefireXml.length.toLong() * 2
        val ops = MutatingBeforeCapture(adapter, workspace) { root ->
            // The first report doubles AFTER the selection; the second one appears with
            // the size that no longer fits beside it.
            Files.writeString(root.resolve("r/a.xml"), surefireXml + surefireXml)
            Files.writeString(root.resolve("r/b.xml"), surefireXml)
        }

        val refused = CorePublishJUnitReportsStep.executeWithLimits(
            input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
            ctx = contextWith(ops),
            maxTotalPublishedBytes = ceiling,
        )

        val failed = assertInstanceOf(PublishJUnitReportsFailureOutput::class.java, refused)
        assertEquals(FailureKind.USER, failed.failureKind)
        assertTrue(failed.message.contains("ceiling of $ceiling"), failed.message)
        assertTrue(
            failed.message.contains("capture failed"),
            "the refusal must come from the copy that retains the bytes, got: ${failed.message}",
        )
        assertNothingRetained()
        assertTrue(
            sink.appended.none { it is ArtifactArchived },
            "a refused publication must not be announced as archived",
        )
    }

    @Test
    fun `the receipt names the bytes the copy retained when the report changed between the selection and the capture`() {
        // The receipt is minted from what the STORE holds, never from what the selection
        // measured: the report that grew before the copy read it is published with the
        // grown size and with the summary of the grown bytes.
        Files.createDirectories(workspace.resolve("r"))
        Files.writeString(workspace.resolve("r/a.xml"), surefireXml)
        Files.createDirectories(controlRoot)
        val sink = RecordingSink()
        val adapter = ArchiveArtifactsOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )
        val ops = MutatingBeforeCapture(adapter, workspace) { root ->
            Files.writeString(root.resolve("r/a.xml"), rewrittenXml)
        }

        val published = assertInstanceOf(
            PublishedReportsOutput::class.java,
            CorePublishJUnitReportsStep.executeWithLimits(
                input = PublishJUnitReportsInput(artifacts = "r/*.xml"),
                ctx = contextWith(ops),
            ),
        )

        val report = published.receipts.single()
        assertEquals(rewrittenXml.length.toLong(), report.sizeBytes, "the receipt names the RETAINED bytes")
        assertEquals(Sha256.ofText(rewrittenXml), report.sha256)
        val blob = controlRoot.resolve("artefacts/run-1/stage-a/_blobs").resolve(report.sha256)
        assertEquals(report.sizeBytes, Files.size(blob), "the retained bytes are the ones the receipt names")
        val capturedSummary = JUnitReportParser.parse(Files.newInputStream(blob), "blob")
        assertEquals(capturedSummary.tests, report.tests, "the summary is the parse of the retained bytes")
        assertEquals(capturedSummary.failures, report.failures)
        assertNotEquals(
            3,
            report.tests,
            "the summary describes the report the copy retained, not the one the selection saw",
        )
    }
}
