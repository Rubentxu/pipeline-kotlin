package dev.rubentxu.pipeline.v2.events

import dev.rubentxu.pipeline.v2.domain.CatchErrorBuildResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

// =============================================================================
// Error-handling events
// =============================================================================

/**
 * Emitted when catchError catches an inner failure.
 * @param stageName The stage containing the catchError block
 * @param buildResult The build result override (null = use Jenkins default UNSTABLE)
 * @param stageResult The stage result after catch (UNSTABLE or FAILURE)
 * @param message The user-provided message from catchError
*/
@Serializable
@SerialName("CatchErrorTriggered")
data class CatchErrorTriggered(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    // Typed. The wire spelling is unchanged — `.wireToken`, not `.name`, because
    // these have always travelled UPPER CASE. Both fields share one vocabulary with the
    // catchError scope that produced them, so `stageResult` can no longer drift into a
    // token that `buildResult` never meant.
    @Serializable(with = OptionalBuildResultWireSerializer::class)
    val buildResult: CatchErrorBuildResult? = null,
    @Serializable(with = CatchErrorBuildResult.Serializer::class)
    val stageResult: CatchErrorBuildResult,
    @Serializable(with = OptionalStringWireSerializer::class)
    val message: String? = null,
) : DomainEvent {
    override val kind: String get() = "CatchErrorTriggered"
    override fun withSequence(sequence: Long): CatchErrorTriggered = copy(sequence = sequence)
}

/**
 * Emitted when unstable(message) marks the stage as unstable.
 * @param stageName The stage containing the unstable step
 * @param message The user-provided message
*/
@Serializable
@SerialName("StageMarkedUnstable")
data class StageMarkedUnstable(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageName: String,
    val message: String,
) : DomainEvent {
    override val kind: String get() = "StageMarkedUnstable"
    override fun withSequence(sequence: Long): StageMarkedUnstable = copy(sequence = sequence)
}
