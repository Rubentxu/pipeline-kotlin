package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.runtime.durable.SagaCompensationBinding
import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.credentials.executor.WithCredentialsExecutor
import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.domain.CompiledPipeline
import dev.rubentxu.pipeline.v2.domain.IdGenerator
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.Clock
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.runtime.durable.OperationJournal
import dev.rubentxu.pipeline.v2.runtime.durable.ReplayCursorStore
import dev.rubentxu.pipeline.v2.domain.durable.EffectReplayPolicy
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.SandboxProfile
import java.nio.file.Path

/**
 * Where a run's durable state lives.
 *
 * This group decides **whether the run survives the process**: the journal,
 * the cursor store, the event sink and the Saga seam. The in-memory world
 * binds in-memory implementations of all four; the durable (`--db`) world binds
 * the SQLite ones.
 *
 * ## What it does NOT decide
 *
 * Nothing here says the two worlds are otherwise identical, because they are
 * not, and pretending otherwise would be a lie in a KDoc. Two facts of
 * [RunPolicy] differ too, and both on purpose:
 *
 * - `credentialProvider`: the in-memory world passes **no** provider,
 *   so a Step that reads a credential gets `NotConfigured` — the honest answer
 *   for a run with nowhere to look;
 * - `controlDirRoot`: necessarily different, because the two worlds keep their
 *   control state in different places.
 *
 * And the two worlds do not even have the same set of execution routes: the
 * scripted-frontend form is resolved only in the durable world. That
 * asymmetry predates this file and is the honest reason to be careful with
 * the phrase "the same pipeline in both worlds".
 *
 * What this grouping buys is narrower and true: **the difference is now in
 * one reviewable place instead of spread over eighteen arguments at two call
 * sites.** Before, any of the eighteen could differ between the worlds and
 * nothing said which.
 */
data class RunState(
    val journal: OperationJournal,
    val cursorStore: ReplayCursorStore,
    val eventSink: EventSink,
    // The run's output-wake signal, shared between the live observer (which
    // parks on it) and the shell path (which announces committed chunks on
    // it). Null for the volatile world and for callers with no observer.
    val outputWakeups: dev.rubentxu.pipeline.v2.runtime.observation.WakeupSignal? = null,
    val sagaBinding: SagaCompensationBinding,
)

/**
 * Everything a run was GIVEN: the ports it may use, the permissions it holds
 * and the places it writes to.
 *
 * Grouped by seam, not by convenience: each field below answers a different
 * question ("when is it now?", "may it reach the network?", "where does it keep
 * its control state?"), so a reviewer can read one group without holding the
 * others in mind.
 *
 * ## What this group does NOT decide
 *
 * Two facts of a run are CONSEQUENCES of this group, and they are derived rather than
 * passed, because a caller could contradict either of them:
 *
 * - the **shell transport** — the workspace root, the sandbox profile, the network
 *   egress and the workspace ownership all follow from fields already here;
 * - the **output retention** — a product decision, not a caller's.
 *
 * Both are derived by [dev.rubentxu.pipeline.v2.runtime.durable.canonicalShellOptions]
 * and [dev.rubentxu.pipeline.v2.runtime.durable.canonicalOutputRetention].
 */
data class RunPolicy(
    val clock: Clock,
    // The run's source of opaque identifiers. It travels with the clock because the two
    // are the SAME kind of fact: an ambient read the run was GIVEN, so that the engine
    // never has to reach for the machine's clock or the process's entropy on its own.
    // One instance per run: a run that drew its identities from two generators could
    // not promise that no two of them repeat.
    val idGenerator: IdGenerator,
    val effectReplayPolicy: EffectReplayPolicy,
    val controlDirRoot: Path,
    val sandboxProfile: SandboxProfile,
    val workspace: RuntimeWorkspaceTransport,
    val credentialProvider: CredentialProvider?,
    val withCredentialsExecutor: WithCredentialsExecutor?,
    val allowNetwork: Boolean,
    val secretPatternRegistry: SecretPatternRegistry,
    /**
     * The configuration the steps of this run will see.
     *
     * It is a POLICY input and not a derived fact: it is what the caller
     * was given (the snapshot a client handed to the service, or nothing),
     * and the run's shell transport derives from it —the same way the
     * workspace and the sandbox profile do.
     *
     * It is EMPTY by default, and the default is the historical behaviour:
     * a run that was given no configuration projects no configuration into
     * the environment of its steps.
     */
    val configuration: RunConfiguration = RunConfiguration.EMPTY,
    /**
     * The PARAMETERS the run was started with, checked against the declaration its pipeline
     * compiled.
     *
     * It is a POLICY input and not a derived fact: it is what the caller was given —the
     * values a client delivered, plus the defaults the declaration carries for the ones
     * nobody delivered— and the run's steps read it through its own capability.
     *
     * It is EMPTY by default, and the default is the historical behaviour: a run that was
     * given no parameters carries none, and a step that reads a parameter the run does not
     * declare fails by name instead of answering a value nobody delivered.
     */
    val parameters: dev.rubentxu.pipeline.v2.domain.step.RunParameterValues =
        dev.rubentxu.pipeline.v2.domain.step.RunParameterValues.EMPTY,
    /**
     * The provider the run resolves its `withTools` scopes through.
     *
     * It is a POLICY input: it is what the caller was given — the installations of this machine,
     * or the broker of a controller the run was started under. It is null by default, and null
     * means "the installations of this machine", which is the historical behaviour: a run that
     * was given no provider resolves its tools locally, and a run that was given one never
     * looks there. The two are never combined.
     */
    val toolProvider: dev.rubentxu.pipeline.v2.domain.tool.ToolProvider? = null,
    /**
     * The provider the run resolves its `withEnvironment` references through.
     *
     * It is a POLICY input: it is what the caller was given — the catalogue of
     * this machine, or the source a controller the run was started under
     * publishes. It is null by default, and null means "the catalogue of this
     * machine", which is the historical behaviour: a run that was given no
     * provider resolves its environments locally, and a run that was given one
     * never looks there. The two are never combined.
     */
    val environmentProvider: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentProvider? = null,
)

/**
 * The description of "run this pipeline" that both worlds hand to
 * [runCanonical].
 *
 * [runCanonical] has exactly two call sites — one per world — and both of them
 * build one of these. There is no third, and there is no other way to reach
 * the canonical run, so the two worlds can only differ in the VALUES they put
 * here. Before this type existed they could differ in any of eighteen
 * arguments, at either of two call sites, and nothing said which.
 *
 * What the values may differ in is written down where it is decided, not here:
 * the [state] group and the two fields of [policy] that differ on purpose.
 */
data class RunRequest(
    val pipeline: CompiledPipeline,
    val runId: RunId,
    val state: RunState,
    val policy: RunPolicy,
    val composition: PreResolvedComposition,
    // The live tracing seam. It travels with the REQUEST and not with the
    // durable state, and the distinction is not cosmetic: the state is what a
    // RESUMED run reads back, and an observer of a process that is long gone
    // is not a fact a resumed run may inherit. A resumed run gets a fresh
    // observer and a fresh span, never the previous attempt's.
    val telemetry: PipelineTelemetry,
)
