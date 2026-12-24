package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.StepArgument
import dev.rubentxu.pipeline.v2.domain.StepArgumentType
import dev.rubentxu.pipeline.v2.domain.StepArguments
import dev.rubentxu.pipeline.v2.domain.StepDescriptor
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.durable.Effect
import dev.rubentxu.pipeline.v2.domain.durable.ReplayPolicy
import dev.rubentxu.pipeline.v2.domain.durable.TypedStepOutput
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue
import dev.rubentxu.pipeline.v2.domain.step.EXECUTION_LOCATION_CAPABILITY
import dev.rubentxu.pipeline.v2.domain.step.StepCodec
import dev.rubentxu.pipeline.v2.domain.step.StepContract
import dev.rubentxu.pipeline.v2.domain.step.StepDefinition
import dev.rubentxu.pipeline.v2.domain.step.StepHandler
import dev.rubentxu.pipeline.v2.domain.step.StepHandlerContext
import dev.rubentxu.pipeline.v2.domain.step.StepRegistryBuilder
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation as ExecutionSite
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The producer's declaration of one coverage verification: which report, which scope of
 * that report, and the floor the scope's LINE coverage must reach.
 *
 * Nothing is inferred: [report] is the workspace-relative path the producer declares,
 * ([scopeKind], [scopeName]) name the scope whose LINE counter is judged — the report
 * itself by default, or one named package or class — and [minPercent] is the whole
 * percent the covered proportion must reach. A report that holds no declaration for
 * the scope, a counter over no lines, and bytes no parser can judge are three different
 * answers and stay three: none of them is a pass at any threshold, because a floor
 * judges coverage and absent evidence is not coverage.
 *
 * [required] (default true) governs absence only: a required verification whose report
 * or scope is absent fails, while an optional one answers ABSENT — still not a pass,
 * only an honoured declaration that the evidence may not exist. Invalid bytes and a
 * zero counter fail either way: the producer declared a report there, and what is
 * there does not judge.
 *
 * Backward compatibility: this is a NEW key. Every existing step keeps its bytes and
 * its semantics untouched; this step adds a verdict, not a publication, and captures
 * nothing.
 */
data class VerifyCoverageInput(
    val report: String,
    val scopeKind: String = JaCoCoScope.KIND_REPORT,
    val scopeName: String? = null,
    val minPercent: Int,
    val required: Boolean = true,
    val maxReportBytes: Long = DEFAULT_MAX_REPORT_BYTES,
) {
    init {
        require(report.isNotBlank()) { "core.coverage.verify requires a non-blank report path" }
        require(minPercent in 0..100) { "minPercent must be a whole percent between 0 and 100, got $minPercent" }
        require(maxReportBytes > 0L) { "maxReportBytes must be positive" }
        // The scope law is held here so a declaration that cannot say what it scopes
        // fails at decode, before one file is read.
        JaCoCoScope.fromWire(scopeKind, scopeName)
    }

    /** The scope this verification judges, as declared on the wire. */
    fun scope(): JaCoCoScope = JaCoCoScope.fromWire(scopeKind, scopeName)

    companion object {
        const val DEFAULT_MAX_REPORT_BYTES: Long = JaCoCoParseLimits.DEFAULT_MAX_BYTES
    }
}

/**
 * The verification passed: the declared scope's LINE counter, parsed from the report,
 * reaches [minPercent]. [percent] is the judged proportion the verdict was taken on,
 * carried whole so a reader never has to re-derive it from counts it was not shown.
 */
data class CoverageVerifiedOutput(
    val report: String,
    val scopeKind: String,
    val scopeName: String?,
    val missed: Long,
    val covered: Long,
    val percent: Long,
    val minPercent: Int,
) : TypedStepOutput {
    override val outcome: StepOutcome get() = StepOutcome.Success
}

/**
 * An optional verification found no report, or no declaration for its scope. This is
 * the declaration honoured, NOT a pass: the status says absent, and a required
 * verification never reaches this output — it fails.
 */
data class CoverageAbsentOutput(
    val report: String,
    val scopeKind: String,
    val scopeName: String?,
) : TypedStepOutput {
    override val outcome: StepOutcome get() = StepOutcome.Success
}

/** Typed failure of the verification, carrying the kind the law of the case declares. */
data class VerifyCoverageFailureOutput(
    val failureKind: FailureKind,
    val message: String,
) : TypedStepOutput {
    override val outcome: StepOutcome get() = StepOutcome.Failure(PipelineFailure(failureKind, message))
}

/**
 * The single authority for the `core.coverage.verify` wire format of the INPUT.
 *
 * The DSL façade in `pipeline-scripting-api` builds the payload with the same canonical
 * key order this codec writes, and the compatibility between the two is measured by
 * `CoreVerifyCoverageStepTest`, so an author's declaration and the step's decode are one
 * format under test, not two hand-written ones. Unlike a declared-only optional, the
 * scope pair is written whole — the name as null for the report scope — because the
 * pair is one fact: a kind without its name (or a name without its kind) is half a
 * scope, and halves are refused at decode.
 */
object CoreVerifyCoverageWireCodec : StepCodec<VerifyCoverageInput> {

    override fun encode(value: VerifyCoverageInput): EncodedStepValue =
        EncodedStepValue(canonicalPayload(value))

    /** The canonical JSON text of [value]; every declared field is written. */
    fun canonicalPayload(value: VerifyCoverageInput): String {
        val fields = mutableListOf(
            "\"kind\":\"coverageVerify\"",
            "\"report\":${CorePublishJUnitReportsWireCodec.jsonString(value.report)}",
            "\"scopeKind\":${CorePublishJUnitReportsWireCodec.jsonString(value.scopeKind)}",
            "\"scopeName\":${value.scopeName?.let { CorePublishJUnitReportsWireCodec.jsonString(it) } ?: "null"}",
            "\"minPercent\":${value.minPercent}",
            "\"required\":${value.required}",
            "\"maxReportBytes\":${value.maxReportBytes}",
        )
        return fields.joinToString(",", "{", "}")
    }

    override fun decode(encoded: EncodedStepValue): VerifyCoverageInput {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(encoded.value)
            .let { it as kotlinx.serialization.json.JsonObject }
        fun prim(name: String): String? =
            (obj[name] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
        require(prim("kind") == "coverageVerify") {
            "core.coverage.verify payload kind must be 'coverageVerify'"
        }
        val report = obj.getValue("report").let { (it as kotlinx.serialization.json.JsonPrimitive).content }
        val minPercent = requireNotNull(prim("minPercent")?.toIntOrNull()) {
            "core.coverage.verify requires the declared 'minPercent' floor"
        }
        return VerifyCoverageInput(
            report = report,
            scopeKind = prim("scopeKind") ?: JaCoCoScope.KIND_REPORT,
            scopeName = prim("scopeName"),
            minPercent = minPercent,
            required = prim("required")?.toBooleanStrictOrNull() ?: true,
            maxReportBytes = prim("maxReportBytes")?.toLongOrNull() ?: VerifyCoverageInput.DEFAULT_MAX_REPORT_BYTES,
        )
    }

    /** The arguments this step accepts, as the catalogue publishes them. */
    override fun schema(): String = StepArguments(
        arguments = listOf(
            StepArgument(
                name = "report",
                type = StepArgumentType.STRING,
                required = true,
                description = "the workspace-relative path of the JaCoCo XML report to judge",
            ),
            StepArgument(
                name = "scopeKind",
                type = StepArgumentType.STRING,
                required = false,
                description = "the scope whose LINE counter is judged: report (default), package or class",
            ),
            StepArgument(
                name = "scopeName",
                type = StepArgumentType.STRING,
                required = false,
                description = "the declared name of the package or class scope; absent for the report scope",
            ),
            StepArgument(
                name = "minPercent",
                type = StepArgumentType.NUMBER,
                required = true,
                description = "the whole-percent floor the scope's LINE coverage must reach; below it the step fails",
            ),
            StepArgument(
                name = "required",
                type = StepArgumentType.BOOLEAN,
                required = false,
                description = "whether an absent report or scope fails the step (default true; absence is never a pass)",
            ),
            StepArgument(
                name = "maxReportBytes",
                type = StepArgumentType.NUMBER,
                required = false,
                description = "the hard cap on the size of the report the parser will read",
            ),
        ),
    ).jsonSchema("core.coverage.verify")
}

/**
 * `core.coverage.verify` — the explicit verdict over one declared JaCoCo LINE counter.
 *
 * The step answers the whole verification law in one place:
 *  1. the declared path is read under the stage workspace root — an absolute path or
 *     one that climbs out of the root is an authoring refusal, never a read elsewhere;
 *  2. the report is parsed as a tree and the declared scope's direct-child LINE counter
 *     is taken from that parse ([JaCoCoReportParser]): no counter is ever lifted from
 *     the bytes by position, pattern or ordering;
 *  3. the verdict is fail-closed at every step: an absent report or scope fails unless
 *     the author declared the verification optional (and then the status says ABSENT),
 *     bytes no parser can judge fail as invalid content, a counter over no lines fails
 *     as the absence of evidence it is, and a proportion under [VerifyCoverageInput.minPercent]
 *     fails naming both numbers;
 *  4. only a parsed counter at or over the floor answers VERIFIED, carrying the counts
 *     and the percent it was judged on.
 *
 * Capability discipline: the handler consumes EXECUTION_LOCATION (the workspace root)
 * only. It emits nothing, captures nothing and writes nothing — a verdict, like the
 * publication it complements, is read from the bytes the workspace holds at the
 * declared path, and the failure of a test stage never costs the reading. Failures are
 * returned as typed outputs (never thrown): the boundary re-classifies a thrown handler
 * as ENGINE, while these verdicts are SCRIPT (authoring law) or USER (report content).
 */
object CoreVerifyCoverageStep {

    val KEY: PluginStepId = PluginStepId("core.coverage.verify")

    /** The output wire format: the canonical kind plus the status the step decided. */
    private const val OUTPUT_KIND = "coverageVerify"

    private val outputCodec = object : StepCodec<TypedStepOutput> {
        override fun encode(value: TypedStepOutput): EncodedStepValue = when (value) {
            is CoverageVerifiedOutput -> EncodedStepValue(
                buildString {
                    append("{\"kind\":\"$OUTPUT_KIND\",\"status\":\"VERIFIED\"")
                    append(",\"report\":${CorePublishJUnitReportsWireCodec.jsonString(value.report)}")
                    append(",\"scopeKind\":${CorePublishJUnitReportsWireCodec.jsonString(value.scopeKind)}")
                    append(",\"scopeName\":${value.scopeName?.let { CorePublishJUnitReportsWireCodec.jsonString(it) } ?: "null"}")
                    append(",\"missed\":${value.missed},\"covered\":${value.covered}")
                    append(",\"percent\":${value.percent},\"minPercent\":${value.minPercent}")
                    append("}")
                },
            )
            is CoverageAbsentOutput -> EncodedStepValue(
                "{\"kind\":\"$OUTPUT_KIND\",\"status\":\"ABSENT\"" +
                    ",\"report\":${CorePublishJUnitReportsWireCodec.jsonString(value.report)}" +
                    ",\"scopeKind\":${CorePublishJUnitReportsWireCodec.jsonString(value.scopeKind)}" +
                    ",\"scopeName\":${value.scopeName?.let { CorePublishJUnitReportsWireCodec.jsonString(it) } ?: "null"}}",
            )
            is VerifyCoverageFailureOutput -> EncodedStepValue(
                "{\"kind\":\"$OUTPUT_KIND\",\"status\":\"FAILED\"" +
                    ",\"failureKind\":${CorePublishJUnitReportsWireCodec.jsonString(value.failureKind.name)}" +
                    ",\"message\":${CorePublishJUnitReportsWireCodec.jsonString(value.message)}}",
            )
            else -> throw IllegalArgumentException(
                "core.coverage.verify output codec cannot encode ${value::class.simpleName}",
            )
        }

        override fun decode(encoded: EncodedStepValue): TypedStepOutput {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(encoded.value)
                .let { it as kotlinx.serialization.json.JsonObject }
            fun prim(name: String): String? =
                (obj[name] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
            require(prim("kind") == OUTPUT_KIND) {
                "core.coverage.verify output payload kind must be '$OUTPUT_KIND'"
            }
            fun requiredText(name: String): String =
                requireNotNull(prim(name)) {
                    "core.coverage.verify output payload is missing the field '$name'"
                }
            return when (prim("status")) {
                "VERIFIED" -> CoverageVerifiedOutput(
                    report = requiredText("report"),
                    scopeKind = requiredText("scopeKind"),
                    scopeName = prim("scopeName"),
                    missed = requiredText("missed").toLong(),
                    covered = requiredText("covered").toLong(),
                    percent = requiredText("percent").toLong(),
                    minPercent = requiredText("minPercent").toInt(),
                )
                "ABSENT" -> CoverageAbsentOutput(
                    report = requiredText("report"),
                    scopeKind = requiredText("scopeKind"),
                    scopeName = prim("scopeName"),
                )
                "FAILED" -> VerifyCoverageFailureOutput(
                    failureKind = FailureKind.valueOf(requiredText("failureKind")),
                    message = prim("message").orEmpty(),
                )
                else -> throw IllegalArgumentException(
                    "core.coverage.verify output status must be VERIFIED, ABSENT or FAILED",
                )
            }
        }
    }

    private val descriptor = StepDescriptor(
        stepId = "core.coverage.verify",
        name = "verifyCoverage",
        jenkinsSurface = "",
        jenkinsDivergence = "there is no Jenkins step that judges a coverage floor: a coverage " +
            "floor is usually enforced by scraping the report " +
            "with text tools that take whichever counter they find last; here the producer " +
            "declares the report, the scope and the floor, the counter is read from the " +
            "parsed tree at that scope, and absent, invalid and empty evidence all fail " +
            "closed instead of passing as zero.",
        configRef = "",
        executionLocation = ExecutionLocation.AGENT,
        effects = listOf(Effect.READ_ONLY),
        replayPolicy = ReplayPolicy.MEMOIZED,
    )

    private val handler: StepHandler<VerifyCoverageInput, TypedStepOutput> =
        StepHandler { input, ctx -> execute(input, ctx) }

    internal fun execute(input: VerifyCoverageInput, ctx: StepHandlerContext): TypedStepOutput {
        val site: ExecutionSite = ctx.capabilities.get(EXECUTION_LOCATION_CAPABILITY, ExecutionSite::class)
        val root: Path = site.cwd
        val declared = Path.of(input.report)
        if (declared.isAbsolute) {
            return failure(
                FailureKind.SCRIPT,
                "core.coverage.verify: the declared report '${input.report}' is absolute; " +
                    "declare a workspace-relative path",
            )
        }
        val resolved = root.resolve(declared).normalize()
        if (!resolved.startsWith(root.normalize())) {
            return failure(
                FailureKind.SCRIPT,
                "core.coverage.verify: the declared report '${input.report}' climbs out of the " +
                    "workspace root; refusing to read elsewhere",
            )
        }
        if (!Files.isRegularFile(resolved)) {
            return absentOrFailure(input, "no report stands at the declared path '${input.report}'")
        }
        val verdict = try {
            Files.newInputStream(resolved).use { stream ->
                JaCoCoReportParser.parse(
                    xml = stream,
                    scope = input.scope(),
                    limits = JaCoCoParseLimits(maxBytes = input.maxReportBytes),
                )
            }
        } catch (e: IOException) {
            return failure(
                FailureKind.INFRASTRUCTURE,
                "core.coverage.verify: the report at '${input.report}' cannot be read: ${e.message ?: "unknown"}",
            )
        }
        return when (verdict) {
            is JaCoCoLineVerdict.Present -> {
                if (verdict.percent < input.minPercent.toLong()) {
                    failure(
                        FailureKind.USER,
                        "core.coverage.verify: coverage=${verdict.percent} threshold=${input.minPercent} — " +
                            "the LINE coverage of ${input.scope().describe()} in '${input.report}' is under " +
                            "the floor the declaration states (${verdict.covered} of ${verdict.total} lines)",
                    )
                } else {
                    CoverageVerifiedOutput(
                        report = input.report,
                        scopeKind = input.scopeKind,
                        scopeName = input.scopeName,
                        missed = verdict.missed,
                        covered = verdict.covered,
                        percent = verdict.percent,
                        minPercent = input.minPercent,
                    )
                }
            }
            JaCoCoLineVerdict.Zero -> failure(
                FailureKind.USER,
                "core.coverage.verify: the report at '${input.report}' holds no line for " +
                    "${input.scope().describe()}; a counter over no lines is no evidence",
            )
            JaCoCoLineVerdict.Absent -> absentOrFailure(
                input,
                "the report at '${input.report}' holds no LINE counter for ${input.scope().describe()}",
            )
            is JaCoCoLineVerdict.Invalid -> failure(
                FailureKind.USER,
                "core.coverage.verify: the report at '${input.report}' is invalid: ${verdict.reason}",
            )
        }
    }

    private fun absentOrFailure(input: VerifyCoverageInput, detail: String): TypedStepOutput =
        if (input.required) {
            failure(
                FailureKind.SCRIPT,
                "core.coverage.verify: $detail and the verification is required — " +
                    "absent evidence is not a pass",
            )
        } else {
            CoverageAbsentOutput(
                report = input.report,
                scopeKind = input.scopeKind,
                scopeName = input.scopeName,
            )
        }

    private fun failure(failureKind: FailureKind, message: String): VerifyCoverageFailureOutput =
        VerifyCoverageFailureOutput(failureKind = failureKind, message = message)

    val definition: StepDefinition<VerifyCoverageInput, TypedStepOutput> =
        object : StepDefinition<VerifyCoverageInput, TypedStepOutput> {
            override val contract: StepContract<VerifyCoverageInput, TypedStepOutput> = StepContract(
                key = KEY,
                descriptor = descriptor,
                inputCodec = CoreVerifyCoverageWireCodec,
                outputCodec = outputCodec,
                requiredCapabilities = setOf(EXECUTION_LOCATION_CAPABILITY),
            )

            override val handler: StepHandler<VerifyCoverageInput, TypedStepOutput> =
                this@CoreVerifyCoverageStep.handler
        }

    /** Registers the step through the same open registry seam as any other core step. */
    fun registerInto(builder: StepRegistryBuilder) {
        builder.add(definition)
    }
}
