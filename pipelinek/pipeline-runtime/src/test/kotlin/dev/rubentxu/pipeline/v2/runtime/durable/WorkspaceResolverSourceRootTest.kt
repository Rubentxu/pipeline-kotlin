package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The source-root law every adapter that resolves a user pattern against
 * the workspace obeys: the shared execution location wins when present,
 * and the stage workspace is the fallback. One owner, so the archive and
 * stash adapters cannot drift apart on which directory a pattern means.
 */
class WorkspaceResolverSourceRootTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `the shared current directory wins and is created when missing`() {
        val cwd = tempDir.resolve("scoped/nested")
        val resolver = WorkspaceResolver(tempDir.resolve("control"))
        val location = ExecutionLocation(workspace = WorkspaceLease.Managed(cwd), cwd = cwd)

        val root = resolver.sourceRoot(location, "stage-a", 0)

        assertEquals(cwd, root)
        assertTrue(Files.isDirectory(root), "the named current directory is created")
    }

    @Test
    fun `with no location the stage workspace is the source root and is created`() {
        val controlRoot = tempDir.resolve("control")
        val resolver = WorkspaceResolver(controlRoot)

        val root = resolver.sourceRoot(null, "stage-a", 2)

        assertEquals(resolver.resolve("stage-a", 2), root)
        assertTrue(Files.isDirectory(root), "the stage workspace is created")
    }
}
