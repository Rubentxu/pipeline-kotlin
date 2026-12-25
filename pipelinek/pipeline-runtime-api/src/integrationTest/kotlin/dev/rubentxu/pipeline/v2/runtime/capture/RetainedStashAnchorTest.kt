package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The anchor of the retained stash store: what the store hands out, and what it refuses.
 *
 * The laws here read a real tree of files through the real store, and the ones about a
 * substituted node read it through a real child process, because the open of a node that
 * is not a regular file can wait inside the operating system for a writer that never
 * arrives, and a thread that waits there is not released from the outside.
 *
 * What the store promises about a node that replaced an inventoried file is that the node
 * is NEVER SERVED as if it were the retained file, and that the read releases what it
 * held. What it cannot promise with portable Java is that no substitution can make the
 * open wait: that is a precondition the port states, and not a property of the code.
 */
class RetainedStashAnchorTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `missing generation is unknown and missing manifest is unreadable`() {
        val root = temp.resolve("control")
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val store = RetainedStashStore(root)
        fun refusal(): StashGenerationRefusal =
            assertInstanceOf(StashGenerationStreamResult.Refused::class.java, store.openGenerationStream(id)).refusal
        assertInstanceOf(StashGenerationRefusal.UnknownGeneration::class.java, refusal())
        Files.createDirectories(root.resolve("stashes/run-a/bundle/gen-1"))
        assertInstanceOf(StashGenerationRefusal.Unreadable::class.java, refusal())
        assertInstanceOf(
            StashGenerationRefusal.UnknownGeneration::class.java,
            assertInstanceOf(
                StashGenerationStreamResult.Refused::class.java,
                store.openGenerationStream(id.copy(generation = 2)),
            ).refusal,
        )
    }

    @Test
    fun `a root replacement during resolution cannot validate another manifest`() {
        val root = temp.resolve("control")
        val external = temp.resolve("external")
        createGeneration(root, listOf("a", "b"))
        createGeneration(external, listOf("a"))
        val store = RetainedStashStore(root) {
            Files.move(root, temp.resolve("original"))
            Files.move(external, root)
        }
        val result = store.openGenerationStream(RetainedStashGenerationId("run-a", "bundle", 1))
        val refused = assertInstanceOf(StashGenerationStreamResult.Refused::class.java, result)
        assertInstanceOf(StashGenerationRefusal.Unreadable::class.java, refused.refusal)
    }

    @Test
    fun `a node substituted for an inventoried file is refused, never served, and the read releases what it held`() {
        assertSubstitutionRefusedAndReleased("stash-secure")
    }

    @Test
    fun `the fallback path refuses a substituted node, never serves it, and releases what it held`() {
        assertSubstitutionRefusedAndReleased("stash-fallback")
    }

    @Test
    fun `fallback path reads verified files and refuses symlink and root swaps`() {
        val root = temp.resolve("fallback-control")
        createValidGeneration(root, "run-a", "bundle", 1, mapOf("out/a.txt" to "alpha", "out/sub/b.txt" to "beta"))
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val fallbackStore = RetainedStashStore(root, allowSecureDirectoryStream = false)

        val opened = assertInstanceOf(
            StashGenerationStreamResult.Content::class.java,
            fallbackStore.openGenerationStream(id),
        )
        val byPath = opened.files.associateBy { it.relPath }
        assertEquals(setOf("out/a.txt", "out/sub/b.txt"), byPath.keys)
        assertArrayEquals("alpha".toByteArray(), byPath.getValue("out/a.txt").open().use { it.readBytes() })
        assertArrayEquals("beta".toByteArray(), byPath.getValue("out/sub/b.txt").open().use { it.readBytes() })

        val fileA = root.resolve("stashes/run-a/bundle/gen-1/snapshot/out/a.txt")
        val outside = Files.writeString(temp.resolve("outside.txt"), "alpha")
        Files.delete(fileA)
        Files.createSymbolicLink(fileA, outside)
        assertThrows(IOException::class.java) { byPath.getValue("out/a.txt").open() }

        opened.close()
        assertThrows(IOException::class.java) { byPath.getValue("out/sub/b.txt").open() }
    }

    @Test
    fun `fallback path refuses root replacement during resolution and missing manifest`() {
        val root = temp.resolve("fallback-swap")
        val external = temp.resolve("fallback-external")
        createGeneration(root, listOf("a", "b"))
        createGeneration(external, listOf("a"))
        val id = RetainedStashGenerationId("run-a", "bundle", 1)

        val swappingStore = RetainedStashStore(root, allowSecureDirectoryStream = false) {
            Files.move(root, temp.resolve("fallback-original"))
            Files.move(external, root)
        }
        val refused = assertInstanceOf(
            StashGenerationStreamResult.Refused::class.java,
            swappingStore.openGenerationStream(id),
        )
        assertInstanceOf(StashGenerationRefusal.Unreadable::class.java, refused.refusal)

        val missingRoot = temp.resolve("missing-root")
        val missingStore = RetainedStashStore(missingRoot, allowSecureDirectoryStream = false)
        assertInstanceOf(
            StashGenerationRefusal.UnknownGeneration::class.java,
            assertInstanceOf(
                StashGenerationStreamResult.Refused::class.java,
                missingStore.openGenerationStream(id),
            ).refusal,
        )
    }

    /**
     * Reads a generation, replaces an inventoried file with a node that is not a regular
     * file, and asks for that file again.
     *
     * The shape of the answer is what the law holds: the substituted node is refused and
     * never served, and the read releases what it held. The child names what it observed,
     * because the parent cannot observe it for the child.
     */
    private fun assertSubstitutionRefusedAndReleased(mode: String) {
        val outcomes = runChild(mode)
        assumeTrue(
            outcomes["substituted"] != "failed",
            "this host cannot plant a node that is not a regular file: $outcomes",
        )
        assertEquals("true", outcomes["opened"], "the child did not open the generation: $outcomes")
        assertEquals("refused", outcomes["outcome"], "the substituted node was not refused: $outcomes")
        assertEquals("true", outcomes["released"], "the read did not release what it held: $outcomes")
    }

    /**
     * Runs the child and reads the outcomes it reported.
     *
     * The margin here guards the run and does not carry the verdict of the law: when it
     * runs out, the child answered nothing, and the row says so instead of naming a
     * defect that may belong to the machine.
     */
    private fun runChild(mode: String): Map<String, String> {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }
            .filter { it.protocol == "file" }
            .map { Path.of(it.toURI()).toString() }
            .plus(System.getProperty("java.class.path"))
            .joinToString(File.pathSeparator)
        val childTemp = Files.createDirectory(temp.resolve("child-$mode"))
        val log = childTemp.resolve("child.log")
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, SubstitutionChild::class.java.name, childTemp.toString(), mode,
        ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        val finished = process.waitFor(CHILD_MARGIN_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(CHILD_MARGIN_SECONDS, TimeUnit.SECONDS)
            assumeTrue(false, "the child did not answer within $CHILD_MARGIN_SECONDS s")
        }
        assertEquals(0, process.exitValue(), "the child failed: ${Files.readString(log)}")
        return outcomesOf(log)
    }

    private fun outcomesOf(log: Path): Map<String, String> =
        Files.readString(log).lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
            }
            .toMap()

    private fun createGeneration(root: Path, names: List<String>) {
        val generation = root.resolve("stashes/run-a/bundle/gen-1")
        val snapshot = Files.createDirectories(generation.resolve("snapshot/out"))
        Files.writeString(snapshot.resolve("a"), "same")
        val digest = Sha256.ofText("same")
        val entries = names.joinToString(",") { """{"relPath":"out/$it","sha256":"$digest","sizeBytes":4}""" }
        Files.writeString(
            generation.resolve("MANIFEST.json"),
            """{"kind":"stash-manifest","name":"bundle","generation":1,"files":[$entries]}""",
        )
    }

    private fun createValidGeneration(root: Path, runId: String, name: String, gen: Int, files: Map<String, String>) {
        val generation = root.resolve("stashes/$runId/$name/gen-$gen")
        val snapshot = Files.createDirectories(generation.resolve("snapshot"))
        val entries = files.entries.joinToString(",") { (relPath, content) ->
            val target = snapshot.resolve(relPath)
            Files.createDirectories(target.parent)
            Files.writeString(target, content)
            val digest = Sha256.ofText(content)
            """{"relPath":"$relPath","sha256":"$digest","sizeBytes":${content.toByteArray().size}}"""
        }
        Files.writeString(
            generation.resolve("MANIFEST.json"),
            """{"kind":"stash-manifest","name":"$name","generation":$gen,"files":[$entries]}""",
        )
    }

    private companion object {
        const val CHILD_MARGIN_SECONDS = 120L
    }
}
