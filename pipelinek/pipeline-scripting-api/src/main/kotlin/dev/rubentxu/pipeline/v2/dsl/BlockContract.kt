package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.step.DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS
import dev.rubentxu.pipeline.v2.domain.step.DEFAULT_WAIT_UNTIL_MAX_BACKOFF_MS

/**
 * The owner of the construction of the block steps from the block fact and
 * its children a caller has already read.
 *
 * Each named factory is one valid case: it spells exactly the fields its
 * step occupies and builds the step the direct constructor builds, field
 * for field, defaults included. The children travel as supplied, so the
 * nesting and the order a body declared are the nesting and order the
 * built step carries.
 *
 * One construction rule lives here because it belongs to the construction
 * and to nothing else: a slot names its step, so a blank slot name is
 * refused. The remaining refusals stay where they already were and keep
 * their authority: an unknown timeout unit is refused when the pipeline
 * is compiled, a lock that asks to skip and to wait at once is refused
 * by its typed input when it runs, and the cardinalities an authoring
 * scope declares — a slot names exactly one step, a wait declares at
 * least one — are refused by that scope. This object adds no second
 * validation on top of the consumer's.
 */
internal object BlockContract {

    /** Builds the workspace path read, in its temporary form when [tmp]. */
    fun pwd(tmp: Boolean = false): StepSpec.Pwd = StepSpec.Pwd(tmp = tmp)

    /** Builds the unix classification read. */
    fun isUnix(): StepSpec.IsUnix = StepSpec.IsUnix()

    /** Builds the reference to the external script at [path]. */
    fun load(path: String): StepSpec.Load = StepSpec.Load(path = path)

    /** Builds the polling body over [body] with its recurrence bounds. */
    fun waitUntil(
        initialRecurrencePeriod: Long = DEFAULT_WAIT_UNTIL_INITIAL_RECURRENCE_PERIOD_MS,
        maxBackoffMs: Long = DEFAULT_WAIT_UNTIL_MAX_BACKOFF_MS,
        body: List<StepSpec> = emptyList(),
    ): StepSpec.WaitUntilBlock = StepSpec.WaitUntilBlock(
        initialRecurrencePeriod = initialRecurrencePeriod,
        maxBackoffMs = maxBackoffMs,
        body = body,
    )

    /** Builds the scope that announces [steps] with its bookend events. */
    fun timestamps(steps: List<StepSpec>): StepSpec.Timestamps =
        StepSpec.Timestamps(steps = steps)

    /** Builds the colour-decorated body over [steps]. */
    fun ansiColor(
        colorMapName: String = "xterm",
        steps: List<StepSpec>,
    ): StepSpec.AnsiColor = StepSpec.AnsiColor(colorMapName = colorMapName, steps = steps)

    /** Builds the body that asks for the execution target [label]. */
    fun nodeNoOp(label: String? = null, steps: List<StepSpec>): StepSpec.NodeNoOp =
        StepSpec.NodeNoOp(label = label, steps = steps)

    /** Builds the mark at [ordinal], named [label] when given. */
    fun milestone(ordinal: Int, label: String? = null): StepSpec.Milestone =
        StepSpec.Milestone(ordinal = ordinal, label = label)

    /** Builds the body that runs under the deadline [time] [unit]. */
    fun timeout(time: Long, unit: String, steps: List<StepSpec>): StepSpec.TimeoutBlock =
        StepSpec.TimeoutBlock(time = time, unit = unit, steps = steps)

    /** Builds the body that runs again on failure, [count] attempts in all. */
    fun retry(
        count: Int,
        conditions: List<String>? = null,
        steps: List<StepSpec>,
    ): StepSpec.RetryBlock = StepSpec.RetryBlock(count = count, conditions = conditions, steps = steps)

    /** Builds the naming of [step] as [slotName]. */
    fun slot(slotName: String, step: StepSpec): StepSpec.Slot {
        requireSlotName(slotName)
        return StepSpec.Slot(slotName = slotName, step = step)
    }

    /**
     * The one construction rule a slot carries.
     *
     * Throws [IllegalArgumentException] when [slotName] is blank: the name
     * is the address a plugin uses to ask for the step, and a blank address
     * would name nothing.
     */
    fun requireSlotName(slotName: String) {
        require(slotName.isNotBlank()) { "StepSpec.Slot.slotName must not be blank" }
    }

    /** Builds the body that holds [resource] while [steps] run. */
    fun lock(
        resource: String,
        timeoutSeconds: Int? = null,
        reason: String? = null,
        skipIfLocked: Boolean = false,
        steps: List<StepSpec>,
    ): StepSpec.Lock = StepSpec.Lock(
        resource = resource,
        timeoutSeconds = timeoutSeconds,
        reason = reason,
        skipIfLocked = skipIfLocked,
        steps = steps,
    )
}
