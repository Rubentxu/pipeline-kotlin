package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue
import java.util.Locale

/**
 * The canonical wire payload of a coverage verification declaration.
 *
 * The producer states every fact the verdict is judged on — the report path, the scope
 * whose LINE counter counts, the percent floor, and whether absence is tolerable — and
 * none of it is inferred from a file name, a directory or a position in the document.
 *
 * The key order written here is the canonical form the runtime codec pins in
 * `CoreVerifyCoverageWireCodec` (pipeline-runtime); the compatibility between the two is
 * measured by `CoreVerifyCoverageStepTest`, so the façade and the step are ONE format
 * under test, not two hand-written ones. The scope pair is written whole — the name as
 * null for the report scope — because kind and name are one fact.
 */
object CoverageVerificationPayload {

    /** The registry key the declaration lowers to. */
    val STEP_KEY: PluginStepId = PluginStepId("core.coverage.verify")

    /** The scope kind that judges the report's own LINE counter. */
    const val SCOPE_REPORT: String = "report"

    /** The scope kind that judges one named package's LINE counter. */
    const val SCOPE_PACKAGE: String = "package"

    /** The scope kind that judges one named class's LINE counter. */
    const val SCOPE_CLASS: String = "class"

    /** The default hard cap on a report the parser will read (10 MiB). */
    const val DEFAULT_MAX_REPORT_BYTES: Long = 10L * 1024L * 1024L

    /**
     * Builds the canonical payload text of one coverage verification declaration.
     *
     * @param report the workspace-relative path of the JaCoCo XML report to judge.
     * @param scopeKind the scope whose LINE counter is judged: [SCOPE_REPORT] (default),
     *   [SCOPE_PACKAGE] or [SCOPE_CLASS].
     * @param scopeName the declared name of the package or class scope; must be absent
     *   for the report scope and present for the other two.
     * @param minPercent the whole-percent floor the scope's LINE coverage must reach.
     * @param required whether an absent report or scope fails the step; absence is never
     *   a pass either way — when false the verdict says ABSENT instead.
     * @param maxReportBytes the hard cap on the size of a report the parser will read.
     * @return the encoded input, in the canonical form of the step's codec.
     * @throws IllegalArgumentException when the declaration breaks the input law the runtime
     *   decoder holds: a blank report, an unknown scope kind, a name that contradicts the
     *   kind, a [minPercent] outside 0–100, or a non-positive [maxReportBytes].
     */
    fun encode(
        report: String,
        scopeKind: String = SCOPE_REPORT,
        scopeName: String? = null,
        minPercent: Int,
        required: Boolean = true,
        maxReportBytes: Long = DEFAULT_MAX_REPORT_BYTES,
    ): EncodedStepValue {
        require(report.isNotBlank()) { "verifyCoverage requires a non-blank report path" }
        // The same scope law the runtime decoder holds: refusing here means an authoring
        // mistake fails the declaration, not a run with a broken decode.
        when (scopeKind) {
            SCOPE_REPORT -> require(scopeName == null) {
                "the report scope declares no name; the name '$scopeName' scopes nothing"
            }
            SCOPE_PACKAGE -> require(!scopeName.isNullOrBlank()) {
                "a package scope requires the package name it declares"
            }
            SCOPE_CLASS -> require(!scopeName.isNullOrBlank()) {
                "a class scope requires the class name it declares"
            }
            else -> throw IllegalArgumentException(
                "unknown coverage scope kind '$scopeKind': declared kinds are $SCOPE_REPORT, $SCOPE_PACKAGE, $SCOPE_CLASS",
            )
        }
        require(minPercent in 0..100) { "minPercent must be a whole percent between 0 and 100, got $minPercent" }
        require(maxReportBytes > 0L) { "maxReportBytes must be positive" }
        val fields = mutableListOf(
            "\"kind\":\"coverageVerify\"",
            "\"report\":${jsonString(report)}",
            "\"scopeKind\":${jsonString(scopeKind)}",
            "\"scopeName\":${scopeName?.let { jsonString(it) } ?: "null"}",
            "\"minPercent\":$minPercent",
            "\"required\":$required",
            "\"maxReportBytes\":$maxReportBytes",
        )
        return EncodedStepValue(fields.joinToString(",", "{", "}"))
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(Locale.ROOT, ch.code)) else append(ch)
            }
        }
        append('"')
    }
}

/**
 * Declares the verification of one JaCoCo LINE counter against a percent floor.
 *
 * The verification parses the declared report as a tree and judges the LINE counter
 * the declared scope declares as its direct child — the report itself by default, or
 * one named package or class. The verdict is fail-closed: an absent report or scope
 * fails unless [required] is false (and then the verdict says ABSENT, never a pass),
 * bytes no parser can judge fail as invalid, a counter over no lines fails, and a
 * proportion under [minPercent] fails naming both numbers. No verdict is ever lifted
 * from the document by position or pattern.
 *
 * The façade is offered at stage level and inside a body ([StepBodyScope] form), and
 * both forms delegate to the same payload authority in [CoverageVerificationPayload] —
 * one declaration, not two. The body form exists because a body of steps is written
 * against the body contract, and an extension on the stage scope alone does not
 * resolve there.
 *
 * @param report the workspace-relative path of the JaCoCo XML report to judge.
 * @param scopeKind the scope whose LINE counter is judged: report (default), package or class.
 * @param scopeName the declared name of the package or class scope; absent for the report scope.
 * @param minPercent the whole-percent floor the scope's LINE coverage must reach.
 * @param required whether an absent report or scope fails the step (default true).
 * @param maxReportBytes the hard cap on the size of a report the parser will read.
 * @throws IllegalArgumentException when the declaration breaks the input law: a blank
 *   report, an unknown scope kind, a name contradicting the kind, a [minPercent]
 *   outside 0–100, or a non-positive [maxReportBytes].
 */
fun StageScope.verifyCoverage(
    report: String,
    scopeKind: String = CoverageVerificationPayload.SCOPE_REPORT,
    scopeName: String? = null,
    minPercent: Int,
    required: Boolean = true,
    maxReportBytes: Long = CoverageVerificationPayload.DEFAULT_MAX_REPORT_BYTES,
) {
    declareCoverageVerification(report, scopeKind, scopeName, minPercent, required, maxReportBytes)
}

/**
 * Declares the verification of one JaCoCo LINE counter against a percent floor, inside
 * a body of steps.
 *
 * The same declaration the stage-level form makes, with the same parameters and values
 * by default: a body is written against [StepBodyScope], so the verification is
 * declared through this form inside `steps { }`, `dir { }` and any other body. Both
 * forms delegate to the same payload authority in [CoverageVerificationPayload].
 *
 * @param report the workspace-relative path of the JaCoCo XML report to judge.
 * @param scopeKind the scope whose LINE counter is judged: report (default), package or class.
 * @param scopeName the declared name of the package or class scope; absent for the report scope.
 * @param minPercent the whole-percent floor the scope's LINE coverage must reach.
 * @param required whether an absent report or scope fails the step (default true).
 * @param maxReportBytes the hard cap on the size of a report the parser will read.
 * @throws IllegalArgumentException when the declaration breaks the input law the
 *   stage-level form holds: a blank report, an unknown scope kind, a name
 *   contradicting the kind, a [minPercent] outside 0–100, or a non-positive
 *   [maxReportBytes].
 */
fun StepBodyScope.verifyCoverage(
    report: String,
    scopeKind: String = CoverageVerificationPayload.SCOPE_REPORT,
    scopeName: String? = null,
    minPercent: Int,
    required: Boolean = true,
    maxReportBytes: Long = CoverageVerificationPayload.DEFAULT_MAX_REPORT_BYTES,
) {
    declareCoverageVerification(report, scopeKind, scopeName, minPercent, required, maxReportBytes)
}

private fun StepEmitter<*>.declareCoverageVerification(
    report: String,
    scopeKind: String,
    scopeName: String?,
    minPercent: Int,
    required: Boolean,
    maxReportBytes: Long,
) {
    registryStep(
        stepKey = CoverageVerificationPayload.STEP_KEY,
        encodedInput = CoverageVerificationPayload.encode(
            report, scopeKind, scopeName, minPercent, required, maxReportBytes,
        ),
    )
}
