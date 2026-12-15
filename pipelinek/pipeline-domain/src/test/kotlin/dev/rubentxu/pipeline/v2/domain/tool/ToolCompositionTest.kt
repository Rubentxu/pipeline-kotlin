package dev.rubentxu.pipeline.v2.domain.tool

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.ExecutionContext
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.step.BodyContextProjection
import dev.rubentxu.pipeline.v2.domain.step.BodyContextDerivation
import dev.rubentxu.pipeline.v2.domain.step.BodyRuntimeValue
import dev.rubentxu.pipeline.v2.domain.step.deriveChildExecutionContext
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf

/**
 * The one composition rule of a tool scope, exercised as the pure function
 * it is: `PATH` structural, exports lexical, conflicts refused by name.
 */
class ToolCompositionTest {

    private fun materialization(
        name: String,
        version: String,
        bin: List<String>,
        exports: Map<String, String> = emptyMap(),
    ) = ToolMaterialization(
        release = ToolRelease(name, version, Digest("digest-$name-$version")),
        root = "/opt/tools/$name/$version",
        binDirectories = bin,
        exports = exports,
    )

    private fun composed(
        parentPath: String?,
        materializations: List<ToolMaterialization>,
    ): Map<String, String> = assertInstanceOf<ToolComposition.Composed>(
        composeToolEnvironment(parentPath, materializations),
    ).environment

    @Test
    fun `tool directories come before the parent PATH without duplicates`() {
        val separator = File.pathSeparator
        val environment = composed(
            "/usr/bin${separator}/opt/tools/probe/1/bin${separator}/bin",
            listOf(materialization("probe", "1", listOf("/opt/tools/probe/1/bin"))),
        )

        assertEquals(
            "/opt/tools/probe/1/bin${separator}/usr/bin${separator}/bin",
            environment["PATH"],
            "the tool bin precedes the parent entries and its duplicate occurrence is dropped",
        )
    }

    @Test
    fun `a nested composition shadows the outer scope because its directories come first`() {
        val separator = File.pathSeparator
        val outer = composed(
            "/usr/bin",
            listOf(materialization("probe", "1", listOf("/opt/tools/probe/1/bin"))),
        )
        val inner = composed(
            outer["PATH"],
            listOf(materialization("probe", "2", listOf("/opt/tools/probe/2/bin"))),
        )

        assertEquals(
            "/opt/tools/probe/2/bin${separator}/opt/tools/probe/1/bin${separator}/usr/bin",
            inner["PATH"],
            "the innermost activation wins resolution, and the outer one is restored by not composing",
        )
    }

    @Test
    fun `exports reach the environment and same-value exports do not conflict`() {
        val environment = composed(
            "/usr/bin",
            listOf(
                materialization("probe", "1", listOf("/opt/tools/probe/1/bin"), mapOf("PROBE_HOME" to "/opt/tools/probe/1")),
                materialization("helper", "3", listOf("/opt/tools/helper/3/bin"), mapOf("PROBE_HOME" to "/opt/tools/probe/1")),
            ),
        )

        assertEquals("/opt/tools/probe/1", environment["PROBE_HOME"])
    }

    @Test
    fun `two tools exporting one variable with different values refuse the composition by name`() {
        val refused = assertInstanceOf<ToolComposition.Refused>(
            composeToolEnvironment(
                "/usr/bin",
                listOf(
                    materialization("alpha", "1", listOf("/opt/a/bin"), mapOf("SHARED_HOME" to "/opt/a")),
                    materialization("beta", "1", listOf("/opt/b/bin"), mapOf("SHARED_HOME" to "/opt/b")),
                ),
            ),
        )

        val reason = assertInstanceOf<ToolRefusal.ConflictingExports>(refused.reason)
        assertEquals("SHARED_HOME", reason.variable)
        assertEquals("alpha", reason.firstTool)
        assertEquals("beta", reason.secondTool)
        assertEquals(FailureKind.USER, reason.failureKind)
        assertTrue(reason.message.contains("SHARED_HOME"))
    }

    @Test
    fun `a tool may not export PATH, which the activation composes`() {
        val refused = assertInstanceOf<ToolComposition.Refused>(
            composeToolEnvironment(
                "/usr/bin",
                listOf(materialization("alpha", "1", listOf("/opt/a/bin"), mapOf("PATH" to "/opt/a/bin"))),
            ),
        )

        val reason = assertInstanceOf<ToolRefusal.ReservedExport>(refused.reason)
        assertEquals("PATH", reason.variable)
        assertEquals("alpha", reason.tool)
    }

    @Test
    fun `two releases of one tool in one scope refuse the composition by name`() {
        val refused = assertInstanceOf<ToolComposition.Refused>(
            composeToolEnvironment(
                "/usr/bin",
                listOf(
                    materialization("probe", "1", listOf("/opt/tools/probe/1/bin")),
                    materialization("probe", "2", listOf("/opt/tools/probe/2/bin")),
                ),
            ),
        )

        val reason = assertInstanceOf<ToolRefusal.DuplicateTool>(refused.reason)
        assertEquals("probe", reason.name)
    }

    @Test
    fun `the derived context records releases only, never paths, and leaves the parent untouched`() {
        val parent = ExecutionContext.EMPTY
        val derived = assertInstanceOf<BodyContextDerivation.Derived>(
            deriveChildExecutionContext(
                parent = parent,
                projection = BodyContextProjection.ToolActivation,
                runtime = BodyRuntimeValue.ToolValue(
                    listOf(materialization("probe", "1", listOf("/opt/tools/probe/1/bin"))),
                ),
            ),
        )

        assertEquals(ExecutionContext.EMPTY, parent, "the parent context is not mutated by a derivation")
        val overlay = derived.context.overlays.single()
        val tools = assertInstanceOf<dev.rubentxu.pipeline.v2.domain.ContextOverlay.Tools>(overlay)
        assertEquals(
            listOf(ToolRelease("probe", "1", Digest("digest-probe-1"))),
            tools.releases,
            "the durable frame holds the verified identity and no installation path",
        )
    }
}
