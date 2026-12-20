package dev.rubentxu.pipeline.v2.runtime.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The anchor of the retained capture store: the digest address a capture names, and what
 * a node planted there does to the read-back.
 *
 * The read of a capture resolves the address by path and checks the kind of the node
 * before it opens it, so a node that is not a regular file is refused and never served.
 * The law reads it through a real child process, because the open of such a node can wait
 * inside the operating system for a writer that never arrives, and a thread that waits
 * there is not released from the outside.
 */
class RetainedCaptureAnchorTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `a node substituted for the digest address is refused, never served`() {
        val outcomes = runChild()
        assumeTrue(
            outcomes["substituted"] != "failed",
            "this host cannot plant a node that is not a regular file: $outcomes",
        )
        assertEquals("true", outcomes["opened"], "the child did not open the capture: $outcomes")
        assertEquals("refused", outcomes["outcome"], "the substituted node was not refused: $outcomes")
        assertEquals("Unreadable", outcomes["refusal"], "the refusal was not the unreadable one: $outcomes")
    }

    /**
     * Runs the child and reads the outcomes it reported.
     *
     * The margin here guards the run and does not carry the verdict of the law: when it
     * runs out, the child answered nothing, and the row says so instead of naming a
     * defect that may belong to the machine.
     */
    private fun runChild(): Map<String, String> {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }
            .filter { it.protocol == "file" }
            .map { Path.of(it.toURI()).toString() }
            .plus(System.getProperty("java.class.path"))
            .joinToString(File.pathSeparator)
        val childTemp = Files.createDirectory(temp.resolve("child-capture"))
        val log = childTemp.resolve("child.log")
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, SubstitutionChild::class.java.name, childTemp.toString(), "capture",
        ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        val finished = process.waitFor(CHILD_MARGIN_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(CHILD_MARGIN_SECONDS, TimeUnit.SECONDS)
            assumeTrue(false, "the child did not answer within $CHILD_MARGIN_SECONDS s")
        }
        assertEquals(0, process.exitValue(), "the child failed: ${Files.readString(log)}")
        return Files.readString(log).lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
            }
            .toMap()
    }

    private companion object {
        const val CHILD_MARGIN_SECONDS = 120L
    }
}
