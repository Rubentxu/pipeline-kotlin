package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue
import dev.rubentxu.pipeline.v2.domain.step.StepCapability
import dev.rubentxu.pipeline.v2.domain.step.StepCapabilityAccess
import dev.rubentxu.pipeline.v2.domain.step.StepHandlerContext
import dev.rubentxu.pipeline.v2.events.HtmlReportEntry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import kotlin.reflect.KClass

/**
 * The declared residue of `core.publishHTML`.
 *
 * Two shapes of one law: a publication whose capture committed with pending cleanup
 * announces the leftovers on the step output instead of dropping them — the bundle
 * stays valid either way — and the output codec round-trips them while a payload
 * written before the field existed decodes to an explicit absence.
 */
class CorePublishHtmlStepTest {

    private class FakePublishHtmlOps(private val result: PublishHtmlResult) : PublishHtmlOperations {
        override fun publish(input: PublishHtmlInput): PublishHtmlResult = result
    }

    private class Seams(private val ops: PublishHtmlOperations) : StepCapabilityAccess {
        override fun available(): Set<StepCapability> = setOf(PUBLISH_HTML_OPERATIONS_CAPABILITY)

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(key: StepCapability, type: KClass<T>): T = when (key) {
            PUBLISH_HTML_OPERATIONS_CAPABILITY -> ops as T
            else -> throw AssertionError("the step asked for a capability it does not declare: $key")
        }
    }

    private fun execute(input: PublishHtmlInput, ops: PublishHtmlOperations) =
        runBlocking {
            CorePublishHtmlStep.definition.handler.execute(
                input,
                StepHandlerContext(
                    runId = RunId("run-1"),
                    stepIndex = 0,
                    capabilities = Seams(ops),
                ),
            )
        }

    private fun input() = PublishHtmlInput(name = "site", reportDir = "report", reportFiles = "**")

    @Test
    fun `a publication with pending cleanup reaches the step output instead of being dropped`() {
        val pending = "/control/artefacts/run-1/html-site-abc/.backup-1"
        val ops = FakePublishHtmlOps(
            PublishHtmlPublished(
                entries = listOf(
                    HtmlReportEntry(
                        relPath = "index.html",
                        sha256 = "abc",
                        sizeBytes = 5L,
                        captureId = "capture-1",
                    ),
                ),
                targetPath = "/control/artefacts/run-1/html-site-abc",
                publicationId = "publication-1",
                entryPoints = listOf("index.html"),
                pendingCleanup = listOf(java.nio.file.Path.of(pending)),
            ),
        )

        val output = assertInstanceOf(
            CorePublishHtmlStep.PublishHtmlOutput::class.java,
            execute(input(), ops),
        )

        assertEquals(1, output.publishedCount)
        assertEquals(
            listOf(pending),
            output.pendingCleanup,
            "the declared residue travels with the success instead of being dropped",
        )
    }

    @Test
    fun `the output codec round-trips pending cleanup and a legacy envelope decodes to no leftovers`() {
        val codec = CorePublishHtmlStep.definition.contract.outputCodec
        val withPending = CorePublishHtmlStep.PublishHtmlOutput(
            publishedCount = 1,
            skipped = false,
            skipReason = null,
            pendingCleanup = listOf(".backup-1"),
        )
        val decoded = assertInstanceOf(
            CorePublishHtmlStep.PublishHtmlOutput::class.java,
            codec.decode(codec.encode(withPending)),
        )
        assertEquals(withPending, decoded, "the declared residue survives the wire")

        val legacy = assertInstanceOf(
            CorePublishHtmlStep.PublishHtmlOutput::class.java,
            codec.decode(EncodedStepValue("""{"kind":"publishHTML","publishedCount":2,"skipped":false}""")),
        )
        assertEquals(
            emptyList<String>(),
            legacy.pendingCleanup,
            "a payload written before the field existed declares no leftovers, never invented ones",
        )
    }
}
