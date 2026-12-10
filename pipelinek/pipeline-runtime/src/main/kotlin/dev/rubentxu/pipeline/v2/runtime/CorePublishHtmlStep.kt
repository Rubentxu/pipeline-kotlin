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
import dev.rubentxu.pipeline.v2.domain.step.StepCodec
import dev.rubentxu.pipeline.v2.domain.step.StepContract
import dev.rubentxu.pipeline.v2.domain.step.StepDefinition
import dev.rubentxu.pipeline.v2.domain.step.StepHandler
import dev.rubentxu.pipeline.v2.domain.step.StepRegistryBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `core.publishHTML` Step.
 *
 * Captures the workspace files matching an Ant-style `reportFiles` glob as one immutable
 * bundle: every file keeps its original bytes and relative path, and the publication is
 * read back by the capture identities of its manifest even after the workspace changes
 * or is deleted. The `HtmlReportPublished` event is the manifest; no page is generated
 * into the bundle, and an `index.html` the author wrote is declared as its entry point.
 *
 * Jenkins signature: `publishHTML(target)` where `target` is an
 * `HtmlPublisherTarget` in upstream Java. Pipeline-K keeps the public DSL
 * surface narrow and typed (see [publishHTML] in PipelineDsl.kt).
 *
 * ## Capability discipline
 * The handler reaches ONLY [PublishHtmlOperations] through the
 * [PUBLISH_HTML_OPERATIONS_CAPABILITY] typed seam. It never touches `Files`,
 * `AntStyleGlob`, `MessageDigest`, or `EventSink` directly — those belong to
 * [PublishHtmlOperationsAdapter].
 *
 * ## Effect classification
 * `Effect.WRITES_WORKSPACE` is declared because the handler physically writes the
 * captured bundle under the control root. `ReplayPolicy.MEMOIZED` is declared:
 * fresh/rerun captures a new publication with its own identity; resume/reuse
 * reproduces the persisted observation without re-publishing.
 */
object CorePublishHtmlStep {

    val KEY: PluginStepId = PluginStepId("core.publishHTML")

    /**
     * Successful typed output: per-file summaries flow through the HtmlReportPublished event.
     * [pendingCleanup] names the stashed previous visibles the committed batch could not
     * remove, as the capture declared them: the publication is valid either way, and an
     * empty list means nothing stayed behind. No other store holds them.
     */
    data class PublishHtmlOutput(
        val publishedCount: Int,
        val skipped: Boolean,
        val skipReason: PublishHtmlSkipReason?,
        val pendingCleanup: List<String> = emptyList(),
    ) : TypedStepOutput {
        override val outcome: StepOutcome get() = StepOutcome.Success
    }

    /** Typed failure output (SCRIPT / INFRASTRUCTURE). */
    data class PublishHtmlFailureOutput(
        val failureKind: FailureKind,
        val message: String,
    ) : TypedStepOutput {
        override val outcome: StepOutcome get() = StepOutcome.Failure(
            PipelineFailure(failureKind, message),
        )
    }

    private val inputCodec = object : StepCodec<PublishHtmlInput> {
        override fun encode(value: PublishHtmlInput): EncodedStepValue =
            EncodedStepValue(
                Json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("kind", JsonPrimitive("publishHTML"))
                        put("name", JsonPrimitive(value.name))
                        put("reportDir", JsonPrimitive(value.reportDir))
                        put("reportFiles", JsonPrimitive(value.reportFiles))
                        if (value.keepAll) put("keepAll", JsonPrimitive(true))
                        if (value.allowMissing) put("allowMissing", JsonPrimitive(true))
                        if (value.escapeUnderscores) put("escapeUnderscores", JsonPrimitive(true))
                    },
                ),
            )

        override fun decode(encoded: EncodedStepValue): PublishHtmlInput {
            val obj = Json.parseToJsonElement(encoded.value).jsonObject
            require(obj["kind"]?.jsonPrimitive?.content == "publishHTML") {
                "core.publishHTML payload kind must be 'publishHTML'"
            }
            return PublishHtmlInput(
                name = obj.getValue("name").jsonPrimitive.content,
                reportDir = obj.getValue("reportDir").jsonPrimitive.content,
                reportFiles = obj.getValue("reportFiles").jsonPrimitive.content,
                keepAll = obj["keepAll"]?.jsonPrimitive?.content?.toBoolean() ?: false,
                allowMissing = obj["allowMissing"]?.jsonPrimitive?.content?.toBoolean() ?: false,
                escapeUnderscores = obj["escapeUnderscores"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            )
        }

        /** The arguments this step accepts, as the catalogue publishes them. */
        override fun schema(): String = StepArguments(
            arguments = listOf(
                StepArgument(
                    name = "name",
                    type = StepArgumentType.STRING,
                    required = true,
                    description = "the name the report is published with",
                ),
                StepArgument(
                    name = "reportDir",
                    type = StepArgumentType.STRING,
                    required = true,
                    description = "the directory of the report, relative to the workspace",
                ),
                StepArgument(
                    name = "reportFiles",
                    type = StepArgumentType.STRING,
                    required = true,
                    description = "the pattern of the files the report is made of",
                ),
                StepArgument(
                    name = "keepAll",
                    type = StepArgumentType.BOOLEAN,
                    required = false,
                    description = "retention across runs is unsupported; true is refused and false is the default",
                ),
                StepArgument(
                    name = "allowMissing",
                    type = StepArgumentType.BOOLEAN,
                    required = false,
                    description = "whether a missing directory or empty selection is skipped instead of refused",
                ),
                StepArgument(
                    name = "escapeUnderscores",
                    type = StepArgumentType.BOOLEAN,
                    required = false,
                    description = "whether the underscores of the names are escaped",
                ),
            ),
        ).jsonSchema("core.publishHTML")
    }

    private val outputCodec = object : StepCodec<TypedStepOutput> {
        override fun encode(value: TypedStepOutput): EncodedStepValue =
            when (value) {
                is PublishHtmlOutput -> EncodedStepValue(
                    Json.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            put("kind", JsonPrimitive("publishHTML"))
                            put("publishedCount", JsonPrimitive(value.publishedCount))
                            put("skipped", JsonPrimitive(value.skipped))
                            value.skipReason?.let { put("skipReason", JsonPrimitive(it.name)) }
                            if (value.pendingCleanup.isNotEmpty()) {
                                put(
                                    "pendingCleanup",
                                    JsonArray(value.pendingCleanup.map { JsonPrimitive(it) }),
                                )
                            }
                        },
                    ),
                )
                is PublishHtmlFailureOutput -> EncodedStepValue(
                    Json.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            put("kind", JsonPrimitive("publishHTML"))
                            put("outcome", JsonPrimitive("FAILED"))
                            put("failureKind", JsonPrimitive(value.failureKind.name))
                            put("message", JsonPrimitive(value.message))
                        },
                    ),
                )
                else -> throw IllegalArgumentException(
                    "core.publishHTML output codec cannot encode ${value::class.simpleName}",
                )
            }

        override fun decode(encoded: EncodedStepValue): TypedStepOutput {
            val obj = Json.parseToJsonElement(encoded.value).jsonObject
            require(obj["kind"]?.jsonPrimitive?.content == "publishHTML") {
                "core.publishHTML output payload kind must be 'publishHTML'"
            }
            val outcome = obj["outcome"]?.jsonPrimitive?.content
            if (outcome == "FAILED") {
                return PublishHtmlFailureOutput(
                    failureKind = FailureKind.valueOf(obj.getValue("failureKind").jsonPrimitive.content),
                    message = obj.getValue("message").jsonPrimitive.content,
                )
            }
            // A payload written before the field existed carries no pending leftovers;
            // decoding it must not fail, and it must not invent any either.
            return PublishHtmlOutput(
                publishedCount = obj.getValue("publishedCount").jsonPrimitive.content.toInt(),
                skipped = obj["skipped"]?.jsonPrimitive?.content?.toBoolean() ?: false,
                skipReason = obj["skipReason"]?.jsonPrimitive?.content?.let {
                    PublishHtmlSkipReason.valueOf(it)
                },
                pendingCleanup = (obj["pendingCleanup"] as? JsonArray)
                    ?.map { it.jsonPrimitive.content }.orEmpty(),
            )
        }
    }

    private val descriptor = StepDescriptor(
        stepId = "core.publishHTML",
        name = "publishHTML",
        jenkinsSurface = "publishHTML",
        jenkinsDivergence = "Jenkins keeps the reports of the previous runs when keepAll is " +
            "true. Here every publication is an immutable capture written per run and the " +
            "flag has no interpreter, because no retention policy is decided: a call that " +
            "asks for it is refused while the script is written.",
        configRef = "",
        executionLocation = ExecutionLocation.CONTROLLER,
        effects = listOf(Effect.WRITES_WORKSPACE),
        replayPolicy = ReplayPolicy.MEMOIZED,
    )

    private val capabilityRoutedHandler: StepHandler<PublishHtmlInput, TypedStepOutput> =
        StepHandler { input, ctx ->
            val ops: PublishHtmlOperations = ctx.capabilities.get(PUBLISH_HTML_OPERATIONS_CAPABILITY, PublishHtmlOperations::class)
            when (val result = ops.publish(input)) {
                is PublishHtmlPublished -> PublishHtmlOutput(
                    publishedCount = result.entries.size,
                    skipped = false,
                    skipReason = null,
                    // The declared residue travels with the publication instead of being
                    // dropped: the bundle is valid, and these paths still need reconciling.
                    pendingCleanup = result.pendingCleanup.map { it.toString() },
                )
                is PublishHtmlSkipped -> PublishHtmlOutput(
                    publishedCount = 0,
                    skipped = true,
                    skipReason = result.reason,
                )
                is PublishHtmlFailed -> PublishHtmlFailureOutput(
                    failureKind = result.failureKind,
                    message = result.message,
                )
            }
        }

    val definition: StepDefinition<PublishHtmlInput, TypedStepOutput> =
        object : StepDefinition<PublishHtmlInput, TypedStepOutput> {
            override val contract: StepContract<PublishHtmlInput, TypedStepOutput> = StepContract(
                key = KEY,
                descriptor = descriptor,
                inputCodec = inputCodec,
                outputCodec = outputCodec,
                requiredCapabilities = setOf(PUBLISH_HTML_OPERATIONS_CAPABILITY),
            )

            override val handler: StepHandler<PublishHtmlInput, TypedStepOutput> =
                capabilityRoutedHandler
        }

    /** Registers the Step through the same open registry seam as any external plugin. */
    fun registerInto(builder: StepRegistryBuilder) {
        builder.add(definition)
    }
}
