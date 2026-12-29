package dev.rubentxu.pipeline.v2.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * A stash was captured: the run-scoped store holds a new, complete generation of [name].
 *
 * Emitted when `core.stash` successfully copies workspace files into the
 * run-scoped stash directory.
 * ONE event per call (not per file) — journal hygiene
 * The list of [StashedEntry]s carries `sha256` + `sizeBytes` for auditability.
 * Payload is restricted to typed entries — NEVER file content/bytes/data.
 * Durability: the durable side-effect is the directory tree under
 * `<controlRoot>/stashes/<runId>/<name>/`. The event is observability only.
 * @param runId Run ID
 * @param stageName Stage that produced the stash (origin)
 * @param name Logical stash name (re-used by `core.unstash` consumers)
 * @param files Stashed entries (sha256 + size)
 * @param generation The generation this capture published under [name] in [runId]: `1` for
 *   the first stash of the name, one more for every restash. Together with [runId] and [name]
 *   it is the identity a consumer hands to the published stash read port to read these exact
 *   bytes back. `null` means the producer did not state it — an event recorded by a build
 *   that predates the field — and a consumer must not guess it from the store: the absence
 *   is read as absence, never as `1`.
*/
@Serializable
@SerialName("StashCreated")
data class StashCreated(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val name: String,
    val files: List<StashedEntry>,
    val generation: Int? = null,
) : DomainEvent {
    override val kind: String get() = "StashCreated"
    override fun withSequence(sequence: Long): StashCreated = copy(sequence = sequence)
}

/**
 * Emitted when `core.unstash` successfully restores stashed files into a
 * stage workspace.
 * The list of [RestoredEntry]s records `relPath` + `sha256` for auditability
 * and to allow divergence checks on replay.
 * @param runId Run ID
 * @param stageName Stage that consumed the stash (destination)
 * @param name Logical stash name (must match a previous `StashCreated`)
 * @param entries Restored entries
*/
@Serializable
@SerialName("StashRestored")
data class StashRestored(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val name: String,
    val entries: List<RestoredEntry>,
) : DomainEvent {
    override val kind: String get() = "StashRestored"
    override fun withSequence(sequence: Long): StashRestored = copy(sequence = sequence)
}

/**
 * Emitted when `core.stash` or `core.unstash` fails (empty match, missing
 * stash, IO error). The reason is passed through `SecretPatternRegistry.scrub()`
 * BEFORE emit (no-secret-material contract)
*/
@Serializable
@SerialName("StashFailed")
data class StashFailed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val name: String,
    val operation: String, // "stash" or "unstash"
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "StashFailed"
    override fun withSequence(sequence: Long): StashFailed = copy(sequence = sequence)
}

/** Deterministic per-file summary of a stashed file (no content, no timestamp). */
@Serializable
data class StashedEntry(
    val relPath: String,
    val sha256: String,
    val sizeBytes: Long,
)

/** Deterministic per-file summary of a restored file. */
@Serializable
data class RestoredEntry(
    val relPath: String,
    val sha256: String,
    val sizeBytes: Long,
)
