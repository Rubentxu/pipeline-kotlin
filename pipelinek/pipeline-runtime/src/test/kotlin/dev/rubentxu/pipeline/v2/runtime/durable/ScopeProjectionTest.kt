package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockStepNode
import dev.rubentxu.pipeline.v2.domain.ContextOverlay
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.ExecutionContext
import dev.rubentxu.pipeline.v2.domain.OpaqueStepNode
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.StepId
import dev.rubentxu.pipeline.v2.domain.VersionedStepPayload
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ShOptions
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/**
 * The projection of a block scope onto its body's surface, as a table of cases.
 *
 * ## The guarantee under trial
 *
 * Each scope case projects to exactly the child options, the pushed context
 * and the entry announcement the previous inline computation produced: a
 * timeout takes the tighter of its budget and the inherited one, a directory
 * moves the working directory and pushes its path, an environment scope
 * merges its overrides over the parent environment and pushes only its own
 * values, and the scopes without a surface of their own pass everything
 * through and announce nothing — except the timestamps scope, which announces
 * itself and changes nothing.
 *
 * ## Why the instrument is this cheap
 *
 * The projection is pure: it creates no directory, reads no clock and appends
 * no event, so every row runs against values alone, with no sink, journal or
 * filesystem. The expected values are written as the direct computations that
 * preceded the extraction, so a moved rule turns its row red instead of
 * silently changing what a body runs under.
 */
class ScopeProjectionTest {

    @Test
    fun `the scopes without a surface of their own pass through and announce nothing`() {
        val options = options(timeoutMs = 7_000)
        val context = ExecutionContext.EMPTY.pushed(ContextOverlay.Cwd("/ws/base"))

        val cases = listOf(
            BlockShellScope.None,
            BlockShellScope.Retry(maxAttempts = 3),
            BlockShellScope.WaitUntilScope(initialRecurrencePeriod = 250, maxBackoffMs = 5_000),
        )
        for (scope in cases) {
            val projection = ScopeProjection.project(scope, block(), options, context)
            assertEquals(options, projection.shOptions, "scope $scope changed the child options")
            assertEquals(context, projection.context, "scope $scope changed the context")
            assertEquals(ScopeProjection.Entry.None, projection.entry, "scope $scope announced an entry")
        }
    }

    @Test
    fun `a timeout takes the tighter of its budget and the inherited timeout`() {
        val noInherited = ScopeProjection.project(
            BlockShellScope.Timeout(budgetMs = 2_500),
            block(),
            options(timeoutMs = null),
            ExecutionContext.EMPTY,
        )
        assertEquals(2_500L, noInherited.shOptions.timeoutMs)
        assertEquals(
            ScopeProjection.Entry.TimeoutScheduled(
                timeoutSeconds = 2,
                stepName = "step-1",
                stepType = "core.timeout",
            ),
            noInherited.entry,
        )
        assertEquals(ExecutionContext.EMPTY, noInherited.context)

        val inheritedTighter = ScopeProjection.project(
            BlockShellScope.Timeout(budgetMs = 9_000),
            block(),
            options(timeoutMs = 1_500),
            ExecutionContext.EMPTY,
        )
        assertEquals(1_500L, inheritedTighter.shOptions.timeoutMs)
        assertEquals(
            ScopeProjection.Entry.TimeoutScheduled(
                timeoutSeconds = 1,
                stepName = "step-1",
                stepType = "core.timeout",
            ),
            inheritedTighter.entry,
        )

        val budgetTighter = ScopeProjection.project(
            BlockShellScope.Timeout(budgetMs = 4_000),
            block(),
            options(timeoutMs = 8_000),
            ExecutionContext.EMPTY,
        )
        assertEquals(4_000L, budgetTighter.shOptions.timeoutMs)
        assertEquals(
            ScopeProjection.Entry.TimeoutScheduled(
                timeoutSeconds = 4,
                stepName = "step-1",
                stepType = "core.timeout",
            ),
            budgetTighter.entry,
        )
    }

    @Test
    fun `a directory moves the working directory, pushes its path and declares its entry`() {
        val target = Path.of("/ws/sub")
        val previous = Path.of("/ws")
        val keep = SecretHandle.plain("keep")
        val options = options(env = mapOf("KEEP" to keep))

        val projection = ScopeProjection.project(
            BlockShellScope.Directory(target = target, previous = previous),
            block(),
            options,
            ExecutionContext.EMPTY,
        )

        assertEquals(target, projection.shOptions.workingDirectory)
        assertEquals(mapOf("KEEP" to "keep"), materialized(projection.shOptions.env))
        assertEquals(
            ExecutionContext.EMPTY.pushed(ContextOverlay.Cwd("/ws/sub")),
            projection.context,
        )
        assertEquals(
            ScopeProjection.Entry.DirEntered(target = target, previous = previous),
            projection.entry,
        )
    }

    @Test
    fun `the timestamps scope announces itself and changes nothing`() {
        val options = options(timeoutMs = 3_000)

        val projection = ScopeProjection.project(
            BlockShellScope.TimestampsScope,
            block(),
            options,
            ExecutionContext.EMPTY,
        )

        assertEquals(options, projection.shOptions)
        assertEquals(ExecutionContext.EMPTY, projection.context)
        assertEquals(ScopeProjection.Entry.TimestampsEntered, projection.entry)
    }

    @Test
    fun `an environment scope merges its overrides over the parent and pushes only its own`() {
        val keep = SecretHandle.plain("keep")
        val parentEnv = mapOf(
            "MODE" to SecretHandle.plain("parent"),
            "KEEP" to keep,
        )

        val projection = ScopeProjection.project(
            BlockShellScope.EnvScope(
                overrides = listOf("MODE=staging", "PLAIN", "EQ=a=b"),
                parentEnv = parentEnv,
            ),
            block(),
            options(env = parentEnv),
            ExecutionContext.EMPTY,
        )

        assertEquals(
            mapOf("MODE" to "staging", "KEEP" to "keep", "PLAIN" to "", "EQ" to "a=b"),
            materialized(projection.shOptions.env),
        )
        assertSame(keep, projection.shOptions.env.getValue("KEEP"))
        assertEquals(
            ExecutionContext.EMPTY.pushed(
                ContextOverlay.Environment(
                    EnvironmentSpec(mapOf("MODE" to "staging", "PLAIN" to "", "EQ" to "a=b")),
                ),
            ),
            projection.context,
        )
        assertEquals(ScopeProjection.Entry.None, projection.entry)
    }

    @Test
    fun `nesting keeps the outer environment and body path under the inner scope`() {
        val keep = SecretHandle.plain("keep")
        val parentEnv = mapOf("KEEP" to keep)

        // An environment scope nested inside a directory scope: the body path
        // the directory introduced stays in the options and under the overlay.
        val inDirectory = ScopeProjection.project(
            BlockShellScope.EnvScope(overrides = listOf("MODE=staging"), parentEnv = parentEnv),
            block(),
            options(env = parentEnv, workingDirectory = Path.of("/ws/sub")),
            ExecutionContext.EMPTY.pushed(ContextOverlay.Cwd("/ws/sub")),
        )
        assertEquals(Path.of("/ws/sub"), inDirectory.shOptions.workingDirectory)
        assertEquals(
            mapOf("KEEP" to "keep", "MODE" to "staging"),
            materialized(inDirectory.shOptions.env),
        )
        assertEquals(
            listOf(
                ContextOverlay.Cwd("/ws/sub"),
                ContextOverlay.Environment(EnvironmentSpec(mapOf("MODE" to "staging"))),
            ),
            inDirectory.context.overlays,
        )

        // A directory scope nested inside an environment scope: the parent
        // environment stays in the options and under the pushed path.
        val inEnvironment = ScopeProjection.project(
            BlockShellScope.Directory(
                target = Path.of("/ws/sub/deep"),
                previous = Path.of("/ws/sub"),
            ),
            block(),
            options(env = parentEnv, workingDirectory = Path.of("/ws/sub")),
            ExecutionContext.EMPTY.pushed(
                ContextOverlay.Environment(EnvironmentSpec(mapOf("KEEP" to "keep"))),
            ),
        )
        assertEquals(Path.of("/ws/sub/deep"), inEnvironment.shOptions.workingDirectory)
        assertEquals(mapOf("KEEP" to "keep"), materialized(inEnvironment.shOptions.env))
        assertEquals(
            listOf(
                ContextOverlay.Environment(EnvironmentSpec(mapOf("KEEP" to "keep"))),
                ContextOverlay.Cwd("/ws/sub/deep"),
            ),
            inEnvironment.context.overlays,
        )
    }

    // --- the fixtures ------------------------------------------------------

    private fun options(
        timeoutMs: Long? = null,
        env: Map<String, SecretHandle> = emptyMap(),
        workingDirectory: Path? = null,
    ): ShOptions = ShOptions(
        workspaceRoot = Path.of("/ws"),
        captureStdout = true,
        timeoutMs = timeoutMs,
        env = env,
        workingDirectory = workingDirectory,
    )

    private fun block(): BlockStepNode = BlockStepNode(
        id = StepId("step-1"),
        pluginStepId = PluginStepId("core.timeout"),
        payload = VersionedStepPayload(schemaVersion = "1", encoded = "{}"),
        body = listOf(
            OpaqueStepNode(
                id = StepId("child-0"),
                pluginStepId = PluginStepId("sh"),
                payload = VersionedStepPayload(schemaVersion = "1", encoded = "{}"),
            ),
        ),
    )

    private fun materialized(env: Map<String, SecretHandle>): Map<String, String> =
        env.mapValues { (_, value) -> value.borrow { bytes -> String(bytes, Charsets.UTF_8) } }
}

