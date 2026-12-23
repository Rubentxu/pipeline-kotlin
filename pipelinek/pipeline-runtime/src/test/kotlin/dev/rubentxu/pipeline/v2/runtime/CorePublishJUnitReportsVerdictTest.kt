package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

/**
 * The declared verdict of the JUnit publication: publication first, verdict after.
 *
 * A publication that ignores the verdict (`failOnFailure` left silent) publishes red
 * reports without failing — that standing law lives in `CorePublishJUnitReportsStepTest`.
 * These rows measure the opt-in declared here: several report files are captured and
 * parsed, and only then does the set judge — a red aggregate fails carrying its
 * receipts, a set declaring no test is refused as absent evidence, while absent and
 * invalid keep their own verdicts apart from red. The last row runs the production
 * capture adapter, so the archived event and the retention store are observed.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class CorePublishJUnitReportsVerdictTest {

    @TempDir
    lateinit var tempDir: Path

    private val workspace: Path get() = tempDir.resolve("ws")
    private val controlRoot: Path get() = tempDir.resolve("control")

    /** A Surefire report with one failure among three tests. */
    private val surefireXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.PublishSpec" tests="3" failures="1" errors="0" skipped="1" time="2.5">
          <testcase name="ok" classname="PublishSpec" time="1.0"/>
          <testcase name="broken" classname="PublishSpec" time="1.0"><failure message="boom">stack</failure></testcase>
          <testcase name="pending" classname="PublishSpec" time="0.0"><skipped/></testcase>
        </testsuite>
    """.trimIndent()

    /** A fully green Surefire report: every declared total is present and every case passes. */
    private val greenXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.GreenSpec" tests="2" failures="0" errors="0" skipped="0" time="1.0">
          <testcase name="one" classname="GreenSpec" time="0.5"/>
          <testcase name="two" classname="GreenSpec" time="0.5"/>
        </testsuite>
    """.trimIndent()

    /** The jest-junit shape: a wrapper repeating the totals of the suite it wraps. */
    private val vitestXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuites name="vitest tests" tests="2" failures="0" errors="0" time="0.9">
          <testsuite name="src/a.test.ts" timestamp="2026-11-29T00:00:00.000Z" tests="2" failures="0" errors="0" skipped="0" time="0.9">
            <testcase classname="a" name="sums" time="0.4"/>
            <testcase classname="a" name="subtracts" time="0.5"/>
          </testsuite>
        </testsuites>
    """.trimIndent()

    /** A valid report that declares no test at all: evidence of an empty run, not of a passing one. */
    private val zeroXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.rubentxu.ZeroSpec" tests="0" failures="0" errors="0" skipped="0" time="0.0">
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
     * The capture port, faked to the contract the verdict law needs: archive answers
     * with what it is told to answer, and the read-back is verified against the
     * receipt the same way the production adapter verifies it.
     */
    private class FakeArchiveOps(
        private val result: ArchiveArtifactsResult,
        private val storeRoot: Path,
    ) : ArchiveArtifactsOperations {
        val inputs = mutableListOf<ArchiveArtifactsInput>()

        override fun archive(input: ArchiveArtifactsInput): ArchiveArtifactsResult {
            inputs += input
            return result
        }

        override fun openCapture(receipt: CaptureReceipt): CapturedBytesResult {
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

    /** A receipt the capture port would really answer for the named file. */
    private fun receipt(relPath: String) = CaptureReceipt(
        captureId = ArtifactId("capture-$relPath"),
        runId = "run-1",
        stageName = "stage-a",
        name = ArtifactName(relPath),
        blobId = BlobId(Sha256.ofFile(workspace.resolve(relPath))),
        size = Files.size(workspace.resolve(relPath)),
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
    fun `a red verdict travels with its receipts — and a legacy failure decodes with none`() {
        // The verdict-after-publication failure is still the FAILED form, now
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
        // At the real seam: the bytes are in the retention store and the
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
}
