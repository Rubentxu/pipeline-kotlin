package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class RetainedStashAnchorTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `missing generation is unknown and missing manifest is unreadable`() {
        val root = temp.resolve("control")
        val id = StashGenerationId("run-a", "bundle", 1)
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
        val result = store.openGenerationStream(StashGenerationId("run-a", "bundle", 1))
        val refused = assertInstanceOf(StashGenerationStreamResult.Refused::class.java, result)
        assertInstanceOf(StashGenerationRefusal.Unreadable::class.java, refused.refusal)
    }

    @Test
    fun `replacement of an inventoried file by a fifo cannot block its open`() {
        assertFifoOpenRefused("secure")
    }

    @Test
    fun `fallback path reads verified files and refuses symlink and root swaps`() {
        val root = temp.resolve("fallback-control")
        createValidGeneration(root, "run-a", "bundle", 1, mapOf("out/a.txt" to "alpha", "out/sub/b.txt" to "beta"))
        val id = StashGenerationId("run-a", "bundle", 1)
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
        val id = StashGenerationId("run-a", "bundle", 1)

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

    @Test
    fun `fallback path refuses replacement of an inventoried file by a fifo without blocking`() {
        assertFifoOpenRefused("fallback")
    }

    private fun assertFifoOpenRefused(mode: String) {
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
            "-cp", classpath, FifoOpenChild::class.java.name, childTemp.toString(), mode,
        ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "child JVM could not be reaped")
                val output = Files.readString(log)
                fail<Unit>("child timed out opening the substituted FIFO; output: $output")
            }
            assertTrue(process.exitValue() == 0, "child failed: ${Files.readString(log)}")
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "child JVM could not be reaped" }
            }
        }
    }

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
}

object FifoOpenChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val base = Path.of(args[0])
        val allowSecure = args.getOrElse(1) { "secure" } != "fallback"
        val root = base.resolve("control")
        val generation = root.resolve("stashes/run-a/bundle/gen-1")
        val snapshot = Files.createDirectories(generation.resolve("snapshot/out"))
        val file = snapshot.resolve("a")
        Files.writeString(file, "same")
        val digest = Sha256.ofText("same")
        Files.writeString(
            generation.resolve("MANIFEST.json"),
            """{"kind":"stash-manifest","name":"bundle","generation":1,"files":[{"relPath":"out/a","sha256":"$digest","sizeBytes":4}]}""",
        )
        val result = RetainedStashStore(root, allowSecureDirectoryStream = allowSecure)
            .openGenerationStream(StashGenerationId("run-a", "bundle", 1))
        check(result is StashGenerationStreamResult.Content) { "generation not opened: $result" }
        result.use {
            Files.delete(file)
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            if (isWindows) {
                Files.createDirectory(file)
            } else {
                val mkfifo = ProcessBuilder("mkfifo", file.toString()).inheritIO().start()
                try {
                    check(mkfifo.waitFor(5, TimeUnit.SECONDS) && mkfifo.exitValue() == 0) { "mkfifo failed" }
                } finally {
                    if (mkfifo.isAlive) {
                        mkfifo.destroyForcibly()
                        check(mkfifo.waitFor(5, TimeUnit.SECONDS)) { "mkfifo could not be reaped" }
                    }
                }
            }
            println("inventory complete; non-regular node substituted; opening")
            System.out.flush()
            try {
                it.files.single().open().use { stream -> stream.read() }
                error("FIFO was accepted")
            } catch (_: IOException) {
                println("FIFO refused")
            }
        }
    }
}
