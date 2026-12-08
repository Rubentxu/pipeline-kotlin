package dev.rubentxu.pipeline.v2.sdk.junit.step

import dev.rubentxu.pipeline.v2.domain.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.StepDescriptor
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Effect
import dev.rubentxu.pipeline.v2.domain.durable.RecoveryPolicy
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.step.StepCapability
import dev.rubentxu.pipeline.v2.domain.step.StepContract
import dev.rubentxu.pipeline.v2.domain.step.StepDefinition
import dev.rubentxu.pipeline.v2.domain.step.StepHandler
import dev.rubentxu.pipeline.v2.domain.step.EXECUTION_LOCATION_CAPABILITY
import dev.rubentxu.pipeline.v2.sdk.WorkspacePathAnchors
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation as ExecutionSite
import java.io.BufferedInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * `junit.results` OFFICIAL_PLUGIN Step
 * Reads a JUnit XML report and produces a typed [JUnitResultsOutput]
 * (a `TypedStepOutput` carrier pairing a [JUnitReportSummary] with the
 * canonical [StepOutcome]).
 * The handler:
 *  - resolves the report path against `workspaceRoot`;
 *  - fails closed with USER kind if the file is missing, empty or
 *    exceeds the `maxReportBytes` cap;
 *  - delegates parsing to [JUnitReportParser];
 *  - when `failOnFailure=true` (default) and the report has failures
 *    or errors, returns a typed [StepOutcome.Failure] (kind=USER) via
 *    the carrier so the canonical engine aborts the pipeline with the
 *    declared kind preserved end-to-end.
 * Throwing a [dev.rubentxu.pipeline.v2.domain.PluginStepException]
 * is funnelled through the registry boundary's generic `catch (e: Exception)`
 * and re-classified as `FailureKind.ENGINE`, losing the declared USER kind.
 * Returning a [JUnitResultsOutput] makes the boundary project the carrier's
 * `outcome` via `produced as? TypedStepOutput`, preserving the declared
 * kind end-to-end. This mirrors the [dev.rubentxu.pipeline.v2.runtime.CoreShellOutput]
 * pattern that `core.sh` already uses.
 * The contract declares an
 * Empty capability set. The
 * handler reads the workspace path and the report bytes directly from
 * the typed input; it never reaches RuntimeContext. A future
 * Follow-up introduces a typed WORKSPACE_OPERATIONS_CAPABILITY
 * Read path that the runtime already supplies
*/
class JUnitResultsStepDefinition : StepDefinition<JUnitResultsInput, JUnitResultsOutput> {

    override val contract: StepContract<JUnitResultsInput, JUnitResultsOutput> = StepContract(
        key = JUnitResultsKey.VALUE,
        descriptor = StepDescriptor(
            stepId = JUnitResultsKey.VALUE.value,
            name = "junit.results",
            jenkinsSurface = "junit",
            jenkinsDivergence = "the Jenkins step archives the test results of the build and publishes them; here the step reads a JUnit report from the " +
                "workspace and returns its summary.",
            configRef = "",
            pluginId = "junit",
            pluginVersion = "0.1.0",
            executionLocation = ExecutionLocation.CONTROLLER,
            effects = listOf(Effect.READ_ONLY),
            replayPolicy = ReplayPolicy.MEMOIZED,
            recoveryPolicy = RecoveryPolicy.None,
        ),
        inputCodec = JUnitResultsInputCodec,
        outputCodec = JUnitResultsOutputCodec,
        // The handler reads the canonical workspace root from
        // the typed WORKSPACE_IDENTITY_CAPABILITY seam. The capability
        // admission is fail-closed before the handler runs when the
        // runtime context does not supply it. The historical
        // `pipeline.workspace.root` system property remains only as a
        // deleted the `workspaceRootResolver` developer-escape
        // hatch, so no system property is consulted anywhere in this Step.
        requiredCapabilities = setOf<StepCapability>(EXECUTION_LOCATION_CAPABILITY),
    )

    override val handler = StepHandler<JUnitResultsInput, JUnitResultsOutput> { input, ctx ->
        // Read the canonical workspace root from the typed
        // capability seam. The capability access is fail-closed: the
        // boundary re-checks the declared capabilities before the
        // handler runs and throws EngineInvariantViolation if any are
        // missing, so reaching this `get(...)` is guaranteed to
        // succeed when the handler was admitted.
        val location: ExecutionSite = ctx.capabilities.get(EXECUTION_LOCATION_CAPABILITY, ExecutionSite::class)
        // The report path anchors on
        // CURRENT_DIRECTORY, so a `dir(...)` scope scopes the report the same
        // way it scopes `sh`. Same value the legacy capability supplied; what
        // changes is that the anchor is now stated rather than implied.
        val capabilityWorkspaceRoot: Path = location.cwd
        // Resolve the effective workspaceRoot:
        // - empty / "." / "./" / not-a-directory: fall back to the
        //   typed workspace identity (set by the binary's
        //   `--workspace <dir>` and threaded through the canonical
        //   capability bridge). This is the seam that makes
        //   `junitResults(reportPath = "build/test-results/test.xml")`
        //   resolve against the actual pipeline workspace without the
        //   caller having to know its absolute path.
        // - absolute: caller-supplied authoritative (CI/test).
        // - any other relative path: resolve against the typed
        //   workspace identity.
        val configured = Paths.get(input.workspaceRoot)
        val resolved: Path = when {
            input.workspaceRoot.isBlank() ||
                input.workspaceRoot == "." ||
                input.workspaceRoot == "./" -> capabilityWorkspaceRoot
            configured.isAbsolute -> if (Files.isDirectory(configured)) configured else capabilityWorkspaceRoot
            Files.isDirectory(configured) -> configured
            else -> capabilityWorkspaceRoot
        }
        // The developer-escape hatch is gone. When no usable base was
        // selected, the run is malformed — falling back to
        // `System.getProperty("pipeline.workspace.root") ?: user.dir` made a
        // broken context silently resolve against whatever directory the JVM
        // started in. The typed `require` below now reports it.
        val workspaceRoot: Path = resolved.also {
            require(Files.isDirectory(it)) {
                "junit.results: workspaceRoot is not a directory: ${it}"
            }
        }
        val reportPath = resolveReport(workspaceRoot, input.reportPath)

        if (!Files.exists(reportPath)) {
            return@StepHandler fail("junit.results: report file not found at $reportPath")
        }
        if (Files.isDirectory(reportPath)) {
            return@StepHandler fail(
                "junit.results: reportPath points at a directory, not a file: $reportPath",
            )
        }
        val sizeBytes: Long = try {
            Files.size(reportPath)
        } catch (e: IOException) {
            // I/O stat failures are INFRASTRUCTURE, not USER — the user's
            // input is fine, the storage layer rejected us.
            return@StepHandler JUnitResultsOutput(
                summary = emptySummary(reportPath),
                outcome = StepOutcome.Failure(
                    PipelineFailure(
                        kind = FailureKind.INFRASTRUCTURE,
                        message = "junit.results: failed to stat report file $reportPath: ${e.message ?: "unknown"}",
                        cause = e,
                    ),
                ),
            )
        }
        if (sizeBytes == 0L) {
            return@StepHandler fail("junit.results: report file is empty (0 bytes): $reportPath")
        }
        if (sizeBytes > input.maxReportBytes) {
            return@StepHandler fail(
                "junit.results: report file is ${sizeBytes} bytes (maxReportBytes=${input.maxReportBytes}); refusing to parse. Raise maxReportBytes in the input if this is intentional.",
            )
        }

        val summary: JUnitReportSummary = Files.newInputStream(reportPath).use { rawStream ->
            // BufferedInputStream gives the SAX parser a chance to read
            // larger chunks efficiently without crossing our cap.
            BufferedInputStream(rawStream, 64 * 1024).use { stream ->
                try {
                    // The budget the input declares is the budget the parser
                    // holds the document to: the cap is applied while the report
                    // is read, and not only to the size of the file.
                    JUnitReportParser.parse(
                        stream,
                        reportPath.toString(),
                        JUnitParseLimits(maxBytes = input.maxReportBytes),
                    )
                } catch (e: JUnitReportParseException) {
                    return@StepHandler JUnitResultsOutput(
                        summary = emptySummary(reportPath),
                        outcome = StepOutcome.Failure(
                            PipelineFailure(
                                kind = FailureKind.USER,
                                message = "junit.results: refusing the report at $reportPath: ${e.message ?: "unknown"}",
                                cause = e,
                            ),
                        ),
                    )
                }
            }
        }

        junitResultsOutcome(summary, input.failOnFailure)
    }

    private fun fail(message: String): JUnitResultsOutput = JUnitResultsOutput(
        summary = emptySummary(Path.of("")),
        outcome = StepOutcome.Failure(PipelineFailure(FailureKind.USER, message)),
    )

    private fun emptySummary(reportPath: Path): JUnitReportSummary = JUnitReportSummary(
        tests = 0,
        failures = 0,
        errors = 0,
        skipped = 0,
        durationSeconds = 0.0,
        reportPath = reportPath.toString(),
    )

    /**
     * Resolve the report path against the current directory and confine it to
     * The workspace root
     * Replaces a bare `if (absolute) path else root.resolve(path)`, which
     * honoured an absolute host path such as `/etc/passwd` and a `..`
     * traversal straight out of the workspace.
*/
    private fun resolveReport(base: Path, rawPath: String): Path =
        WorkspacePathAnchors.against(
            base = base,
            stepKey = JUnitResultsKey.VALUE.value,
            userPath = rawPath,
        )
}

internal fun junitResultsOutcome(summary: JUnitReportSummary, failOnFailure: Boolean): JUnitResultsOutput =
    if (failOnFailure && summary.failed > 0) {
        JUnitResultsOutput(
            summary = summary,
            outcome = StepOutcome.Failure(
                PipelineFailure(
                    kind = FailureKind.USER,
                    message = "junit.results: report has ${summary.failed} failed test(s) " +
                        "(${summary.failures} failures + ${summary.errors} errors out of ${summary.tests}); " +
                        "report=${summary.reportPath}",
                ),
            ),
        )
    } else {
        JUnitResultsOutput.success(summary)
    }
