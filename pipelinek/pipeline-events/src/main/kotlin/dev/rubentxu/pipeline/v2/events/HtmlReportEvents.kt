package dev.rubentxu.pipeline.v2.events

import dev.rubentxu.pipeline.v2.domain.FailureKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

// ---------------------------------------------------------------------------
// See openspec/changes/wu-lpr-090-publish-html
// ---------------------------------------------------------------------------

/**
 * Per-file deterministic summary of a published HTML report (no content,
 * no timestamp). Mirrors StashedEntry/RestoredEntry contract: stable for
 * Fingerprinting, no secret material, compliant
 *
 * @param captureId Identity of THE CAPTURE that holds this file's bytes, the same
 *   identity an archived artifact carries: a consumer reads the exact bytes back by
 *   it, whatever happens to the workspace afterwards. Null says that the entry was
 *   written before reports were captured; such an entry authorizes no capture-scoped
 *   read and a consumer must not invent an identity for it.
*/
@Serializable
data class HtmlReportEntry(
    val relPath: String,
    val sha256: String,
    val sizeBytes: Long,
    val captureId: String? = null,
)

/**
 * Emitted when `core.publishHTML` has captured the files of a report as one immutable
 * bundle. The event IS the manifest of the bundle: it declares what was published and
 * nothing else holds a second list.
 *
 * `entries` is the deterministic per-file summary used for fingerprinting; each entry
 * carries the capture identity its bytes are read back by, with the original bytes and
 * relative paths, and no file is generated into the bundle.
 *
 * @param targetPath Informational only: the location of the visible copies at capture
 *   time. A consumer reads a publication through the capture identities and never
 *   infers a path from this field.
 * @param publicationId Opaque identity of THIS publication, minted per call: two
 *   publications under one `reportName` never share it, and it names no path.
 * @param format The bundle format and its version, `html-bundle/1` for events written
 *   by this runtime. Null says the event predates captured bundles; its entries name
 *   no capture and `targetPath` was the only locator.
 * @param entryPoints The entries a viewer opens first, each one a `relPath` of
 *   `entries`. This version admits one form of entry point: the `index.html` at the
 *   root of the bundle, and only when the author wrote one. Empty when the bundle holds
 *   no `index.html`: nothing is invented, and the viewer lists `entries` itself.
*/
@Serializable
@SerialName("HtmlReportPublished")
data class HtmlReportPublished(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val reportName: String,
    val reportDir: String,
    val entries: List<HtmlReportEntry>,
    val targetPath: String,
    val publicationId: String? = null,
    val format: String? = null,
    val entryPoints: List<String> = emptyList(),
) : DomainEvent {
    override val kind: String get() = "HtmlReportPublished"
    override fun withSequence(sequence: Long): HtmlReportPublished = copy(sequence = sequence)
}

/**
 * Emitted when `core.publishHTML` is invoked with `allowMissing=true` and
 * the report directory is missing or no files match the glob. `reason`
 * is one of the closed values: "DIRECTORY_MISSING" or "NO_FILES_MATCHED".
*/
@Serializable
@SerialName("HtmlReportSkipped")
data class HtmlReportSkipped(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val reportName: String,
    val reportDir: String,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "HtmlReportSkipped"
    override fun withSequence(sequence: Long): HtmlReportSkipped = copy(sequence = sequence)
}

/**
 * Emitted when `core.publishHTML` fails. `failureKind` distinguishes a
 * typed Step failure (`SCRIPT`) from an infrastructure failure
 * (`INFRASTRUCTURE`). `reason` is passed through `SecretPatternRegistry.scrub()`
 * BEFORE emit (no-secret-material contract)
*/
@Serializable
@SerialName("HtmlReportFailed")
data class HtmlReportFailed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val reportName: String,
    val reportDir: String,
    @Serializable(with = FailureKindWireSerializer::class)
    val failureKind: FailureKind,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "HtmlReportFailed"
    override fun withSequence(sequence: Long): HtmlReportFailed = copy(sequence = sequence)
}
