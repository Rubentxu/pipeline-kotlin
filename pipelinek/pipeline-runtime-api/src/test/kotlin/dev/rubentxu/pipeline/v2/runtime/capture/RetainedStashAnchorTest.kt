package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.net.URLClassLoader
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail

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
        assertInstanceOf(StashGenerationRefusal.UnknownGeneration::class.java, store.openGenerationStream(id.copy(generation = 2)).let {
            assertInstanceOf(StashGenerationStreamResult.Refused::class.java, it).refusal
        })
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
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }
            .filter { it.protocol == "file" }
            .map { Path.of(it.toURI()).toString() }
            .plus(System.getProperty("java.class.path"))
            .joinToString(java.io.File.pathSeparator)
        val log = temp.resolve("child.log")
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, FifoOpenChild::class.java.name, temp.toString(),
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
}

object FifoOpenChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val root = Path.of(args.single()).resolve("control")
        val generation = root.resolve("stashes/run-a/bundle/gen-1")
        val snapshot = Files.createDirectories(generation.resolve("snapshot/out"))
        val file = snapshot.resolve("a")
        Files.writeString(file, "same")
        val digest = Sha256.ofText("same")
        Files.writeString(generation.resolve("MANIFEST.json"),
            """{"kind":"stash-manifest","name":"bundle","generation":1,"files":[{"relPath":"out/a","sha256":"$digest","sizeBytes":4}]}""")
        val result = RetainedStashStore(root).openGenerationStream(StashGenerationId("run-a", "bundle", 1))
        check(result is StashGenerationStreamResult.Content) { "generation not opened: $result" }
        result.use {
            Files.delete(file)
            val mkfifo = ProcessBuilder("mkfifo", file.toString()).inheritIO().start()
            try {
                check(mkfifo.waitFor(5, TimeUnit.SECONDS) && mkfifo.exitValue() == 0) { "mkfifo failed" }
            } finally {
                if (mkfifo.isAlive) {
                    mkfifo.destroyForcibly()
                    check(mkfifo.waitFor(5, TimeUnit.SECONDS)) { "mkfifo could not be reaped" }
                }
            }
            println("inventory complete; FIFO substituted; opening")
            System.out.flush()
            try {
                it.files.single().open().use { stream -> stream.read() }
                error("FIFO was accepted")
            } catch (_: java.io.IOException) {
                println("FIFO refused")
            }
        }
    }
}
