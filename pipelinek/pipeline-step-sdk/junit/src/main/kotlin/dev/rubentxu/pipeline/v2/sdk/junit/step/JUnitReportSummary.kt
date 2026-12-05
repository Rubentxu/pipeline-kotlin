package dev.rubentxu.pipeline.v2.sdk.junit.step

/**
 * Counts describe declared or observed tests and their outcomes; the parser
 * refuses contradictory or overflowing counts. A report may omit testcase
 * detail, so declared totals can exceed observed cases. [successful] and
 * [failed] use checked arithmetic even for directly constructed summaries.
 * Duration defaults to zero when absent and reportPath identifies the input.
*/
data class JUnitReportSummary(
    val tests: Int,
    val failures: Int,
    val errors: Int,
    val skipped: Int,
    val durationSeconds: Double,
    val reportPath: String,
) {
    val successful: Int get() = Math.subtractExact(Math.subtractExact(Math.subtractExact(tests, failures), errors), skipped)
    val failed: Int get() = Math.addExact(failures, errors)
    val isClean: Boolean get() = failed == 0 && skipped == 0
}

/**
 * Input for the `junit.results` Step
 * - reportPath: REQUIRED. Either absolute or workspace-relative path to
 *   a JUnit XML report.
 * - workspaceRoot: REQUIRED. The directory the relative path is
 *   resolved against (typically the pipeline --workspace).
 * - failOnFailure: when true (default) the Step produces a typed USER
 *   failure if the report has any failures/errors. When false, the
 *   Step always SUCCEEDS — the summary is still emitted, but a
 *   failure does not abort the pipeline (use this for informational
 *   reporting steps).
 * - maxReportBytes: hard cap on the report size we will read (default
 *   10 MiB). Larger reports fail closed with a USER failure; the
 *   failure message names the limit so the caller can raise it.
*/
data class JUnitResultsInput(
    val reportPath: String,
    val workspaceRoot: String,
    val failOnFailure: Boolean = true,
    val maxReportBytes: Long = DEFAULT_MAX_REPORT_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_REPORT_BYTES: Long = 10L * 1024L * 1024L
    }
}
