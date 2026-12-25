package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The child process that measures what a node substituted for a retained file does to a read.
 *
 * The measurement lives in a child because the parent cannot take it for the child: the
 * open of a node that is not a regular file can wait inside the operating system for a
 * writer that never arrives, and a thread that waits there is not released from the
 * outside. The child therefore does the read, measures it with a margin of its own, and
 * reports what it observed as named outcomes; the parent reads the names.
 *
 * The child reports, for every run:
 *
 *  - `opened`: whether the generation or the capture was readable before the
 *    substitution, so a run that never got that far is told apart from one that did.
 *  - `substituted`: the kind of node planted in place of the retained file, or
 *    `failed` when this host cannot plant one.
 *  - `margin-ms`: the margin the child gave the read before calling it blocked.
 *  - `outcome`: what the read of the substituted node did.
 *  - `released`: whether the read released the resources it held.
 */
object SubstitutionChild {

    @JvmStatic
    fun main(args: Array<String>) {
        val base = Path.of(args[0])
        val mode = args.getOrElse(1) { "stash-secure" }
        val outcomes = linkedMapOf<String, String>()
        when (mode) {
            "capture" -> captureOutcomes(base, outcomes)
            "stash-secure" -> stashOutcomes(base, outcomes, allowSecureDirectoryStream = true)
            "stash-fallback" -> stashOutcomes(base, outcomes, allowSecureDirectoryStream = false)
            else -> outcomes["outcome"] = Outcome.SILENT.name.lowercase()
        }
        report(outcomes)
        // A thread that waits inside the open keeps the JVM alive, and the report is
        // the whole answer of this child, so the JVM leaves as soon as it is written.
        Runtime.getRuntime().halt(0)
    }

    /** The outcomes of a read, by name, because the parent asserts the name and not the prose. */
    enum class Outcome { REFUSED, SERVED, BLOCKED, SILENT, FAILED }

    private fun stashOutcomes(
        base: Path,
        outcomes: MutableMap<String, String>,
        allowSecureDirectoryStream: Boolean,
    ) {
        val root = base.resolve("control")
        val generation = root.resolve("stashes/run-a/bundle/gen-1")
        val snapshot = Files.createDirectories(generation.resolve("snapshot/out"))
        val retained = snapshot.resolve("a")
        Files.writeString(retained, "same")
        val digest = Sha256.ofText("same")
        Files.writeString(
            generation.resolve("MANIFEST.json"),
            """{"kind":"stash-manifest","name":"bundle","generation":1,"files":[{"relPath":"out/a","sha256":"$digest","sizeBytes":4}]}""",
        )
        val opened = RetainedStashStore(root, allowSecureDirectoryStream = allowSecureDirectoryStream)
            .openGenerationStream(RetainedStashGenerationId("run-a", "bundle", 1))
        if (opened !is StashGenerationStreamResult.Content) {
            outcomes["opened"] = "false"
            outcomes["outcome"] = Outcome.SILENT.name.lowercase()
            return
        }
        outcomes["opened"] = "true"
        val file = opened.files.single()
        outcomes["substituted"] = substitute(retained)
        outcomes["margin-ms"] = OPEN_MARGIN_MILLIS.toString()
        val outcome = attempt {
            try {
                file.open().use { it.read() }
                Outcome.SERVED
            } catch (_: IOException) {
                Outcome.REFUSED
            }
        }
        outcomes["outcome"] = outcome.name.lowercase()
        if (outcome == Outcome.BLOCKED) {
            // The handle cannot be closed while the read holds it, so the release of
            // the resources is not observable in this run.
            outcomes["released"] = "unknown"
            return
        }
        opened.close()
        outcomes["released"] = try {
            file.open()
            "false"
        } catch (_: IOException) {
            "true"
        }
    }

    private fun captureOutcomes(base: Path, outcomes: MutableMap<String, String>) {
        val controlRoot = base.resolve("control")
        val blobZone = controlRoot.resolve("artefacts/run-1/stage-a/_blobs")
        val content = "captured-content"
        val sha256 = Sha256.ofText(content)
        Files.createDirectories(blobZone.resolve("captures"))
        Files.writeString(blobZone.resolve(sha256), content)
        val store = RetainedCaptureStore(controlRoot)
        store.record(blobZone, "capture-1", "run-1", "stage-a", "a.txt", sha256, content.length.toLong())
        val before = store.openStream("capture-1")
        outcomes["opened"] = (before is CapturedContentStreamResult.Content).toString()
        (before as? CapturedContentStreamResult.Content)?.stream?.use { it.readBytes() }
        val address = blobZone.resolve(sha256)
        outcomes["substituted"] = substitute(address)
        outcomes["margin-ms"] = OPEN_MARGIN_MILLIS.toString()
        val refusal = AtomicReference<String?>(null)
        outcomes["outcome"] = attempt {
            when (val result = store.openStream("capture-1")) {
                is CapturedContentStreamResult.Refused -> {
                    refusal.set(result.refusal::class.simpleName)
                    Outcome.REFUSED
                }
                is CapturedContentStreamResult.Content -> {
                    result.stream.use { it.readBytes() }
                    Outcome.SERVED
                }
            }
        }.name.lowercase()
        outcomes["refusal"] = refusal.get() ?: "none"
        outcomes["released"] = "not-applicable"
    }

    /**
     * Plants a node that is not a regular file where the retained file was.
     *
     * The kind is named because the parent asserts it: a FIFO is the node whose open
     * waits for a writer, and a host that cannot plant one answers `failed`, which
     * the parent reads as a row that did not measure.
     */
    private fun substitute(file: Path): String {
        Files.delete(file)
        if (System.getProperty("os.name").lowercase().contains("win")) {
            Files.createDirectory(file)
            return "directory"
        }
        val mkfifo = ProcessBuilder("mkfifo", file.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val finished = mkfifo.waitFor(MKFIFO_MARGIN_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            mkfifo.destroyForcibly()
            mkfifo.waitFor(MKFIFO_MARGIN_SECONDS, TimeUnit.SECONDS)
        }
        return if (finished && mkfifo.exitValue() == 0) "fifo" else "failed"
    }

    /**
     * Runs [read] and names what it did.
     *
     * A read that does not answer within [OPEN_MARGIN_MILLIS] is named `blocked`,
     * because that is what the caller sees: an open that waits. The margin is this
     * child's own, and it is reported, so the parent never has to infer it.
     */
    private fun attempt(read: () -> Outcome): Outcome {
        val answer = AtomicReference<Outcome?>(null)
        val thread = Thread {
            try {
                answer.set(read())
            } catch (_: Throwable) {
                answer.set(Outcome.FAILED)
            }
        }
        thread.isDaemon = true
        thread.start()
        thread.join(OPEN_MARGIN_MILLIS)
        return answer.get() ?: if (thread.isAlive) Outcome.BLOCKED else Outcome.SILENT
    }

    private fun report(outcomes: Map<String, String>) {
        for ((name, value) in outcomes) {
            println("$name=$value")
        }
        System.out.flush()
    }

    private const val OPEN_MARGIN_MILLIS = 5_000L
    private const val MKFIFO_MARGIN_SECONDS = 5L
}
