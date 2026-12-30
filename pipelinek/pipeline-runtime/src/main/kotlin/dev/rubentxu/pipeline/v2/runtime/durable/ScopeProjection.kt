package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.ContextOverlay
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.ExecutionContext
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import java.nio.file.Path

/**
 * The projection of a block scope onto the surface its body runs under: a pure
 * function of the scope, the block it wraps, the stage options and the context
 * the scope nests inside.
 *
 * The projection returns a decision, not an effect: the child options, the
 * context after the scope's overlay and the entry the caller has to announce.
 * Creating the directory an entry names and publishing the announcement —
 * with the caller's clock and id generator — stay with the caller, so the
 * computation needs no filesystem, no clock and no event sink, and the table
 * of its cases runs with no infrastructure.
 *
 * Nesting is part of the decision: a scope inherits the context it is handed
 * and pushes its own overlay on top, so the frames an outer scope introduced
 * stay under the inner one, and the options it does not change — the working
 * directory of an environment scope, the environment of a directory scope —
 * pass through untouched.
 */
internal object ScopeProjection {

    /** The projected child surface and the entry its caller has to perform. */
    data class Projection(
        val shOptions: ShOptions,
        val context: ExecutionContext,
        val entry: Entry,
    )

    /** The entry effect a projection declares and its caller performs. */
    sealed interface Entry {

        /** The scope announces nothing and creates nothing on entry. */
        data object None : Entry

        /** A timeout admission: announce the effective budget to the child. */
        data class TimeoutScheduled(
            val timeoutSeconds: Long,
            val stepName: String,
            val stepType: String,
        ) : Entry

        /** A directory entry: create [target], then announce it against [previous]. */
        data class DirEntered(val target: Path, val previous: Path) : Entry

        /** A timestamps entry: announce the scope, and change nothing else. */
        data object TimestampsEntered : Entry
    }

    fun project(
        scope: BlockShellScope,
        block: BlockStepNode,
        stageShOptions: ShOptions,
        context: ExecutionContext,
    ): Projection = when (scope) {
        BlockShellScope.None -> Projection(stageShOptions, context, Entry.None)
        is BlockShellScope.Retry -> Projection(stageShOptions, context, Entry.None)
        // Block deadline becomes the child Sh watchdog budget -
        // the tighter of the block budget and any inherited stage timeout.
        is BlockShellScope.Timeout -> {
            val inherited = stageShOptions.timeoutMs
            val effective = when {
                inherited == null -> scope.budgetMs
                else -> minOf(inherited, scope.budgetMs)
            }
            Projection(
                shOptions = stageShOptions.copy(timeoutMs = effective),
                context = context,
                entry = Entry.TimeoutScheduled(
                    timeoutSeconds = effective / 1000L,
                    stepName = block.id.value,
                    stepType = block.pluginStepId.value,
                ),
            )
        }
        is BlockShellScope.Directory -> Projection(
            shOptions = stageShOptions.copy(workingDirectory = scope.target),
            context = context.pushed(ContextOverlay.Cwd(scope.target.toString())),
            entry = Entry.DirEntered(target = scope.target, previous = scope.previous),
        )
        is BlockShellScope.TimestampsScope -> Projection(
            shOptions = stageShOptions,
            context = context,
            entry = Entry.TimestampsEntered,
        )
        is BlockShellScope.EnvScope -> {
            // Parse env overrides and merge into ShOptions.env
            val envOverrides = scope.overrides.associate { override ->
                val parts = override.split("=", limit = 2)
                if (parts.size == 2) {
                    parts[0] to SecretHandle.plain(parts[1])
                } else {
                    override to SecretHandle.plain("")
                }
            }
            val mergedEnv = scope.parentEnv + envOverrides
            val envSpecValues = envOverrides.mapValues {
                it.value.borrow { bytes -> String(bytes, Charsets.UTF_8) }
            }
            val contextAfterPush = context.pushed(
                ContextOverlay.Environment(EnvironmentSpec(envSpecValues)),
            )
            Projection(
                shOptions = stageShOptions.copy(env = mergedEnv),
                context = contextAfterPush,
                entry = Entry.None,
            )
        }
        // WaitUntil scope passes through ShOptions without special flags.
        // The polling backoff is handled in the wait-until loop that runs the body.
        is BlockShellScope.WaitUntilScope -> Projection(stageShOptions, context, Entry.None)
    }
}
