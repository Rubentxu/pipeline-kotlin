package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.RuntimeConfig

/**
 * The owner of the binding between a [RuntimeConfig] and the scoped contexts
 * that read it while a plan is built.
 *
 * The entry points of the DSL hand this binding to every scope they open —
 * [PipelineScope], [StagesScope] and the stage scope take their config from
 * [current] when the caller spells none — so a synchronous helper such as
 * `pwd()` or `isUnix()` answers from the config the caller bound for this
 * thread instead of from a placeholder. This object owns the stack and its
 * transitions; nothing beside it keeps a second copy of the binding.
 *
 * ## Why the stack lives on the thread
 *
 * The binding is confined to the thread that builds the plan: two threads
 * building at once each read their own config, with no lock and no sharing,
 * because the transfer is explicit — [set] pushes the config a build reads
 * and [clear] pops it. Nesting is the stack's own behaviour: an inner build
 * binds over the outer one, and clearing the inner restores the outer, which
 * is what a caller that compiles a script inside another compilation needs.
 *
 * ## Why absence answers the stub
 *
 * A thread that bound nothing reads [StubRuntimeConfig]: it answers no
 * variable, no property and no platform, so a script built without a port
 * behind it takes the branch that is not the Unix one and names the workspace
 * sentinel. Absence is a stated case of the binding, not a null that every
 * reader would have to guess at.
 *
 * ## Why a failed build cannot contaminate the next one
 *
 * The binding holds no build state: it only stacks configs that callers push
 * and pop. A block that throws while the plan is built leaves the stack
 * exactly as it found it, so the caller that clears in a `finally` block —
 * the discipline the production adapters follow — hands the next build a
 * binding that contains nothing of the failed one.
 */
internal object RuntimeBinding {
    private val stack: ThreadLocal<ArrayDeque<RuntimeConfig>> =
        ThreadLocal.withInitial { ArrayDeque() }

    /** Binds [config] as the config the current thread's scopes read, over any bound before it. */
    fun set(config: RuntimeConfig) {
        stack.get().addLast(config)
    }

    /** Unbinds the config [set] bound last, restoring the one bound before it, if any. */
    fun clear() {
        val q = stack.get()
        if (q.isNotEmpty()) q.removeLast()
        if (q.isEmpty()) stack.remove()
    }

    /**
     * The config the current thread's scopes read: the last one [set] bound
     * and not yet cleared, or [StubRuntimeConfig] when none is bound.
     */
    fun current(): RuntimeConfig =
        stack.get().lastOrNull() ?: StubRuntimeConfig
}

/**
 * The config bound for the current thread, or the stub when none is bound.
 *
 * It is the one question the scoped contexts ask when they open without a
 * config spelled by the caller, so every scope reads the same binding.
 */
internal fun currentRuntimeConfig(): RuntimeConfig =
    RuntimeBinding.current()
