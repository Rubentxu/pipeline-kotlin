package dev.rubentxu.pipeline.v2.events

import dev.rubentxu.pipeline.v2.domain.FailureKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Emitted when a stage in the pipeline starts.
*/
@Serializable
@SerialName("StageStarted")
data class StageStarted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
) : DomainEvent {
    override val kind: String get() = "StageStarted"
    override fun withSequence(sequence: Long): StageStarted = copy(sequence = sequence)
}

/**
 * Emitted when a stage in the pipeline finishes.
*/
@Serializable
@SerialName("StageFinished")
data class StageFinished(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val outcome: String,
) : DomainEvent {
    override val kind: String get() = "StageFinished"
    override fun withSequence(sequence: Long): StageFinished = copy(sequence = sequence)
}

/**
 * Emitted when a stage was NOT executed because its `when` gate
 * evaluated to a decided negative.
 * This event is what makes a conditional observable. Without it, a skipped
 * stage is indistinguishable from a stage that ran and did nothing, and the
 * Per-Step Observability law is violated: an external system could not tell a
 * deliberate skip from a silent no-op.
 * [reason] carries the gate's own diagnostic, so "why did my stage not run"
 * is answerable from the event stream without re-reading the script.
 * A gate that could not be evaluated does NOT produce this event; it fails the
 * run closed instead. Emitting a skip for an unverifiable predicate would be
 * exactly the silent lie this whole design exists to prevent.
*/
@Serializable
@SerialName("StageSkipped")
data class StageSkipped(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stageName: String,
    val reason: String,
) : DomainEvent {
    override val kind: String get() = "StageSkipped"
    override fun withSequence(sequence: Long): StageSkipped = copy(sequence = sequence)
}

/**
 * Emitted when a step within a stage starts.
 *
 * ## The operation this step runs as
 *
 * [opId] names the durable operation the step runs as, in the canonical text form the journal
 * row and the Output Plane use. It is published for a step that runs inside a PARALLEL BRANCH,
 * where the stage index and the step index do not identify the step: two branches of one stage
 * run steps with the same indices, and only this identity tells them apart.
 */
@Serializable
@SerialName("StepStarted")
data class StepStarted(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stepIndex: Int,
    val stepName: String,
    val stepType: String,
    /**
     * The operation identity of a step that runs inside a parallel branch.
     *
     * Absent for a step outside a branch, where the run id, the stage index and the step index
     * already name the step, and where the rows a reader already has keep reading the same way.
     */
    val opId: String? = null,
) : DomainEvent {
    override val kind: String get() = "StepStarted"
    override fun withSequence(sequence: Long): StepStarted = copy(sequence = sequence)
}

/**
 * Emitted when a step within a stage finishes.
 *
 * ## The verdict travels with the event that ends the step
 *
 * [outcome] is the step's result: `success`, `unstable` or `failure` — the words
 * [dev.rubentxu.pipeline.v2.domain.StepOutcome.wireToken] declares. A consumer of the event lane
 * reads the verdict from this event and stops guessing.
 *
 * ## Why it is not a default value
 *
 * There is **no default**: every producer states the verdict explicitly, or states that it has
 * none. A default of `null` would let a producer forget the field and ship an event that claims
 * "unknown" while meaning "I did not think about it", and that difference is invisible downstream.
 * The compiler refusing the call is the cheaper of the two failures.
 *
 * ## What `null` means, and what it does not
 *
 * `null` means the step's execution ended **without a decided outcome** — the case where the
 * boundary's body blew up with something that is not a step failure and the exception propagated.
 * That is genuinely unknown, and it stays unknown: it is not read as success.
 *
 * It is also what a row written by an older build decodes to, because that build published no
 * verdict. A consumer that needs to tell "this build says unknown" from "this build says nothing"
 * negotiates the capability `events.stepoutcome.v1`.
 *
 * ## The event is emitted for a step that FAILED
 *
 * The step boundary appends this event in a `finally`, so a failed step has both a
 * [StepFailed] — which carries the evidence: the failure kind and its message — and this one,
 * which carries the verdict. The two are written from the same
 * [dev.rubentxu.pipeline.v2.domain.StepOutcome], so they cannot disagree.
 *
 * ## The operation this step ran as
 *
 * [opId] names the durable operation the step ran as, in the canonical text form the journal row
 * and the Output Plane use. It is published for a step that runs inside a PARALLEL BRANCH, where
 * the stage index and the step index do not identify the step: two branches of one stage run
 * steps with the same indices, and only this identity tells them apart.
 */
@Serializable
@SerialName("StepFinished")
data class StepFinished(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stepIndex: Int,
    val stepName: String,
    val stepType: String,
    @Serializable(with = OptionalStringWireSerializer::class)
    val outcome: String? = null,
    /**
     * The operation identity of a step that runs inside a parallel branch.
     *
     * Absent for a step outside a branch, where the run id, the stage index and the step index
     * already name the step, and where the rows a reader already has keep reading the same way.
     */
    val opId: String? = null,
) : DomainEvent {
    override val kind: String get() = "StepFinished"
    override fun withSequence(sequence: Long): StepFinished = copy(sequence = sequence)
}

/**
 * Emitted when a step fails (e.g., error step type).
 *
 * ## The stage this failure belongs to
 *
 * [stageIndex] names the stage the failed step belongs to, so a consumer can attribute the
 * failure to its stage **from this event alone**. Before this field existed the failure said
 * which step failed but not which stage that step was in, and the only way to learn it was to
 * join the failure with another event — a join by a step index that is ambiguous between
 * stages, because the same index means a different step in each of them.
 *
 * It is `Int?` and it has **no default**: every producer states the stage it knows, or states
 * that it does not know it. `null` means exactly "this event does not name the stage", never
 * "the stage is 0" — a failure in the first stage and a failure whose stage nobody recorded
 * are two different facts, and only one of them is a stage.
 *
 * `null` is also what a row written by an older build decodes to, because that build published
 * no stage. A consumer that has to tell "this build says unknown" from "this build says
 * nothing" negotiates the capability `events.failurestage.v1`.
 *
 * ## The operation this step ran as
 *
 * [opId] names the durable operation the step ran as, in the canonical text form the journal row
 * and the Output Plane use. It is published for a step that runs inside a PARALLEL BRANCH, where
 * the stage index and the step index do not identify the step: two branches of one stage run
 * steps with the same indices, and only this identity tells them apart. It is what tells a
 * consumer WHICH branch failed, and it is the identity the console of that step is read with.
 */
@Serializable
@SerialName("StepFailed")
data class StepFailed(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    @Serializable(with = AbsentIntWireSerializer::class)
    val stageIndex: Int? = null,
    val stepIndex: Int,
    val stepName: String,
    val stepType: String,
    @Serializable(with = FailureKindWireSerializer::class)
    val failureKind: FailureKind,
    val message: String,
    /**
     * The operation identity of a step that runs inside a parallel branch.
     *
     * Absent for a step outside a branch, where the run id, the stage index and the step index
     * already name the step, and where the rows a reader already has keep reading the same way.
     */
    val opId: String? = null,
) : DomainEvent {
    override val kind: String get() = "StepFailed"
    override fun withSequence(sequence: Long): StepFailed = copy(sequence = sequence)
}

/**
 * Emitted when echo output is captured during step execution.
*/
@Serializable
@SerialName("EchoOutputCaptured")
data class EchoOutputCaptured(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stepIndex: Int,
    val content: String,
) : DomainEvent {
    override val kind: String get() = "EchoOutputCaptured"
    override fun withSequence(sequence: Long): EchoOutputCaptured = copy(sequence = sequence)
}

// =============================================================================
// durable-spine admission observation
// =============================================================================

/**
 * Emitted by the durable spine after each step's reconciliation. Reports which admission law
 * (.. or Other) was observed for the step and the executor-call count seen for THIS resolution
 * Introduced to name the durable-protocol admission laws at the spine rather
 * than only in characterization tests.
*/
@Serializable
@SerialName("StepAdmissionObserved")
data class StepAdmissionObserved(
    override val eventId: String,
    override val runId: String,
    override val sequence: Long,
    @Serializable(with = InstantWireSerializer::class)
    override val occurredAt: Instant,
    val stageIndex: Int,
    val stepIndex: Int,
    val stepKey: String,
    val law: String,
    val executorCalls: Int,
) : DomainEvent {
    override val kind: String get() = "StepAdmissionObserved"
    override fun withSequence(sequence: Long): StepAdmissionObserved = copy(sequence = sequence)
}
