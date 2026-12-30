package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.ContextOverlay
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.PipelineFailure
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.StepOutcome
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StepFailed
import dev.rubentxu.pipeline.v2.runtime.SpanScope
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialLeaseAdmission
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialScopeCleanup
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.LeaseAdmission
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions

/**
 * A credential lease as a body preamble: one owner for admitting the lease,
 * running its body under the leased overlay, and releasing the lease.
 *
 * The acquisition is an effectful preamble that yields an environment overlay; the body
 * itself re-enters the engine through the shared child loop every other block Step uses.
 * Release ALWAYS runs — it is the `finally` of the same attempt that dispatches the body, so
 * it also runs when a child fails or the attempt is cancelled — and its typed outcome is
 * folded with the body's outcome by [mergeBodyAndCleanup], a total pure function of two
 * values. The lease is therefore acquired in order, released exactly once, and the body's
 * failure stays primary when the cleanup also fails.
 *
 * Fail-closed: a [LeaseAdmission.Refused] lease returns BEFORE any child is dispatched, so
 * a lease that cannot be acquired never runs its body. The bindings were already decoded
 * by the pure projection, so a malformed payload never reaches this class.
 *
 * The env overlay reaches children as an immutable derived value: the caller's execution
 * context is not mutated and needs no restore. No secret value is ever put on an event or
 * in an outcome: the overlay travels as handles, and the refusal sentences name
 * credentials, never values.
 */
internal class CredentialBody(
    private val leaseAdmission: CredentialLeaseAdmission,
    private val bodyExecutionEngine: BodyExecutionEngine,
    private val eventSink: EventSink,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) {

    @Suppress("LongParameterList") // Every argument is named and read once; the alternative
    // would be a holder that exists only to satisfy a counting rule.
    suspend fun execute(
        bindings: List<CredentialBindingSpec>,
        block: BlockStepNode,
        runId: RunId,
        stageName: String,
        stageIndex: Int,
        stepIndex: Int,
        stageShOptions: ShOptions,
        parentBodyPath: List<BlockSegment>,
        spanScope: SpanScope,
        reentry: BodyChildDispatcher,
    ): StepOutcome {
        // ADMISSION: the owner of the lease decision says whether the lease was admitted and,
        // when it was refused, says the KIND of the refusal and its sentence ONCE. This class
        // reports that sentence; it does not build it, and it never asks twice for the same one.
        val leased = when (val admission = leaseAdmission.admit(bindings, runId)) {
            is LeaseAdmission.Acquired -> admission.scope
            is LeaseAdmission.Refused -> {
                emitAdmissionFailure(
                    runId = runId, stageIndex = stageIndex, stepIndex = stepIndex,
                    stepName = "${block.pluginStepId.value}", stepType = "withcredentials",
                    failureKind = admission.failureKind,
                    message = admission.message,
                )
                return StepOutcome.Failure(
                    PipelineFailure(admission.failureKind, admission.message),
                )
            }
        }
        val childScope = spanScope.withAmbient(
            spanScope.ambient.pushed(
                ContextOverlay.Environment(
                    dev.rubentxu.pipeline.v2.domain.EnvironmentSpec(
                        leased.env.mapValues { (_, handle) -> handle.borrow { bytes -> String(bytes, Charsets.UTF_8) } },
                    ),
                ),
            ),
        )
        val childShOptions = stageShOptions.copy(env = stageShOptions.env + leased.env)
        // The lease is released on EVERY path (success, typed failure, an exception out of
        // the body, or cancellation). `cleanup` is a `val` assigned in `finally`: it cannot
        // be read before it holds the real outcome, so there is no default value standing in
        // for a fact the engine has not observed yet. The SEAM is `AcquiredCredentialScope.close()`,
        // which is idempotent and cannot throw: it maps a wipe failure to
        // CredentialScopeCleanup.Failed. The underlying close DOES throw, by design, and this
        // is why the seam absorbs it rather than letting it replace the body's outcome.
        val cleanup: CredentialScopeCleanup
        val bodyOutcome = try {
            bodyExecutionEngine.invokeBodyChildren(
                block = block,
                runId = runId,
                stageName = stageName,
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                childShOptions = childShOptions,
                parentBodyPath = parentBodyPath,
                spanScope = childScope,
                leaseBindings = bindings,
                dispatcher = reentry,
            )
        } finally {
            cleanup = leased.close()
        }
        return mergeBodyAndCleanup(bodyOutcome, cleanup)
    }

    /**
     * Emits a typed [StepFailed] for a credential-lease admission failure. The lease
     * rejection happens BEFORE any child StepStarted, so this event is the only per-step
     * observability the outcome has.
     *
     * ## Why this event carries no operation identity
     *
     * A step of a parallel branch publishes the operation it runs as, because the indices do
     * not name it: two branches of one stage run steps with the same stage index and the same
     * step index. This event publishes NO operation, and that is not an omission.
     *
     * The step whose lease was refused is a BODY owner: `core.withCredentials` is dispatched
     * by the canonical engine, so the body owner is not a durable operation of its own — its
     * CHILDREN are. The rejection happens before any child exists, so there is no operation to
     * name: naming one would publish an identity nothing answers to, and a consumer would look
     * for bytes that were never written.
     *
     * Shared with the environment body, which leases credentials under the same rule and
     * reports a refusal the same way.
     */
    fun emitAdmissionFailure(
        runId: RunId,
        stageIndex: Int,
        stepIndex: Int,
        stepName: String,
        stepType: String,
        failureKind: FailureKind,
        message: String,
    ) {
        eventSink.append(
            StepFailed(
                eventId = idGenerator.next(),
                runId = runId.value,
                sequence = 0L,
                occurredAt = clock.now(),
                // The stage this rejection belongs to. The rejection happens before the body's own
                // step starts, so this event is the only thing that says which stage the run
                // stopped in, and it has to say it itself.
                stageIndex = stageIndex,
                stepIndex = stepIndex,
                stepName = stepName,
                stepType = stepType,
                failureKind = failureKind,
                message = message,
            ),
        )
    }
}
