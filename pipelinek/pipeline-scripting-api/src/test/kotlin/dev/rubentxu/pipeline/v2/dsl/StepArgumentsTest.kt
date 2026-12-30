package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.scm.GitScm
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The construction of the workspace steps from their already-read facts.
 *
 * ## The guarantee under trial
 *
 * Every factory builds the step its direct constructor builds, field for
 * field, defaults and declared absences included. The one construction
 * rule those steps carry — a `withTools` scope declares at least one
 * requirement — is refused with the same message through the factory,
 * through the direct constructor and through the rule itself. A blank
 * file path is carried as supplied: refusing it stays with the consumer
 * that projects the step onto its typed input, so this construction adds
 * no earlier or second refusal.
 *
 * ## Why the instrument is this cheap
 *
 * A step is plain data: the rows build steps and read them back, with no
 * store, no file and no clock. The expected values are written as direct
 * constructions, so the table compares the moved construction against
 * the shape that was there before it moved.
 */
class StepArgumentsTest {

    private val body = listOf<StepSpec>(StepSpec.Echo("inside"))
    private val scm = GitScm(url = "https://example.invalid/repo.git", branch = "main")

    @Test
    fun `each factory builds the step its direct constructor builds`() {
        assertEquals(StepSpec.Checkout(scm), StepArguments.checkout(scm))
        assertEquals(
            StepSpec.WriteFile(file = "out.txt", text = "hello", encoding = "UTF-8"),
            StepArguments.writeFile(file = "out.txt", text = "hello"),
        )
        assertEquals(
            StepSpec.WriteFile(file = "out.txt", text = "hello", encoding = "ISO-8859-1"),
            StepArguments.writeFile(file = "out.txt", text = "hello", encoding = "ISO-8859-1"),
        )
        assertEquals(
            StepSpec.ReadFile(file = "out.txt", encoding = "UTF-8"),
            StepArguments.readFile(file = "out.txt"),
        )
        assertEquals(StepSpec.FileExists(file = "out.txt"), StepArguments.fileExists(file = "out.txt"))
        assertEquals(
            StepSpec.WithEnv(overrides = listOf("A=1"), steps = body),
            StepArguments.withEnv(overrides = listOf("A=1"), steps = body),
        )
        assertEquals(
            StepSpec.WithTools(
                requirements = listOf(ToolRequirement(name = "jdk", version = "21")),
                steps = body,
            ),
            StepArguments.withTools(
                requirements = listOf(ToolRequirement(name = "jdk", version = "21")),
                steps = body,
            ),
        )
        assertEquals(
            StepSpec.WithEnvironment(reference = EnvironmentReference(name = "deploy"), steps = body),
            StepArguments.withEnvironment(reference = EnvironmentReference(name = "deploy"), steps = body),
        )
        assertEquals(
            StepSpec.Dir(path = "sub", steps = body),
            StepArguments.dir(path = "sub", steps = body),
        )
    }

    @Test
    fun `the archive and workspace factories carry defaults and absences as supplied`() {
        assertEquals(
            StepSpec.ArchiveArtifacts(artifacts = "build/**", allowEmptyArchive = false, excludes = "", fingerprint = false, artifactName = null),
            StepArguments.archiveArtifacts(artifacts = "build/**"),
        )
        assertEquals(
            StepSpec.ArchiveArtifacts(artifacts = "build/**", allowEmptyArchive = null, excludes = "tmp/**", fingerprint = null, artifactName = "reports"),
            StepArguments.archiveArtifacts(
                artifacts = "build/**", allowEmptyArchive = null, excludes = "tmp/**",
                fingerprint = null, artifactName = "reports",
            ),
        )
        assertEquals(
            StepSpec.ArtifactQuery(artifactName = "reports"),
            StepArguments.artifactQuery(artifactName = "reports"),
        )
        assertEquals(
            StepSpec.ArtifactQuery(artifactName = "reports", name = "renamed"),
            StepArguments.artifactQuery(artifactName = "reports", name = "renamed"),
        )
        assertEquals(StepSpec.DeleteDir(path = "."), StepArguments.deleteDir())
        assertEquals(StepSpec.DeleteDir(path = "sub"), StepArguments.deleteDir(path = "sub"))
        assertEquals(
            StepSpec.CleanWs(deleteDirs = true, patterns = null),
            StepArguments.cleanWs(),
        )
        assertEquals(
            StepSpec.CleanWs(deleteDirs = false, patterns = listOf("build/**")),
            StepArguments.cleanWs(deleteDirs = false, patterns = listOf("build/**")),
        )
    }

    @Test
    fun `a withTools scope without requirements is refused naming the rule, by every path`() {
        val byFactory = assertThrows(IllegalArgumentException::class.java) {
            StepArguments.withTools(requirements = emptyList(), steps = body)
        }
        val byConstructor = assertThrows(IllegalArgumentException::class.java) {
            StepSpec.WithTools(requirements = emptyList(), steps = body)
        }
        val byRule = assertThrows(IllegalArgumentException::class.java) {
            StepArguments.requireToolRequirements(emptyList())
        }
        assertEquals("withTools declares at least one tool requirement", byFactory.message)
        assertEquals("withTools declares at least one tool requirement", byConstructor.message)
        assertEquals("withTools declares at least one tool requirement", byRule.message)
    }

    @Test
    fun `a blank file path is carried as supplied, so the consumer still refuses it`() {
        assertEquals(
            StepSpec.WriteFile(file = " ", text = "hello"),
            StepArguments.writeFile(file = " ", text = "hello"),
        )
        assertEquals(
            StepSpec.ReadFile(file = " "),
            StepArguments.readFile(file = " "),
        )
        assertEquals(
            StepSpec.FileExists(file = " "),
            StepArguments.fileExists(file = " "),
        )
        assertEquals(
            StepSpec.ArchiveArtifacts(artifacts = " "),
            StepArguments.archiveArtifacts(artifacts = " "),
        )
    }
}
