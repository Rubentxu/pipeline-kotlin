package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The batch commitment of the retained-capture store.
 *
 * Four guarantees are under test, and the fixture owns the whole retention tree:
 *
 * - A batch that commits publishes every entry: each record resolves by identity,
 *   each visible carries the committed bytes, and only the batch's own staging
 *   is gone.
 * - A batch that fails mid-commit withdraws instead of publishing partially: no
 *   new record stays, the previous visible is restored byte for byte, and the
 *   primary cause is never replaced.
 * - An adopted address is never taken back, and an address no readable index
 *   proves unowned is conserved and named — never removed on suspicion.
 * - What the take-back cannot remove travels after the cause that stopped the
 *   batch, and concurrent commitments of one namespace never lose a record.
 */
class RetainedBatchCommitTest {

    @TempDir
    lateinit var tempDir: Path

    private val controlRoot: Path get() = tempDir.resolve("control")
    private val artifactDir: Path get() = controlRoot.resolve("artefacts/run-1/stage-a")
    private val blobDir: Path get() = artifactDir.resolve("_blobs")

    private fun store(): RetainedCaptureStore {
        Files.createDirectories(blobDir)
        return RetainedCaptureStore(controlRoot)
    }

    private val minted = java.util.concurrent.atomic.AtomicInteger(0)

    private fun stageEntry(name: String, text: String, occupied: Boolean): PreparedCapture {
        val bytes = text.toByteArray()
        val sha = Sha256.ofBytes(bytes)
        Files.createDirectories(blobDir)
        Files.write(blobDir.resolve(sha), bytes)
        val stagedVisible = Files.createTempFile(tempDir, ".staged-", ".tmp")
        Files.write(stagedVisible, bytes)
        return PreparedCapture(
            captureId = "test-capture-${minted.incrementAndGet()}",
            runId = "run-1",
            stageName = "stage-a",
            name = name,
            sha256 = sha,
            size = bytes.size.toLong(),
            stagedVisible = stagedVisible,
            visibleTarget = artifactDir.resolve(name),
            occupiedBlob = if (occupied) blobDir.resolve(sha) else null,
        )
    }

    private fun recordNames(): Set<String> {
        val records = blobDir.resolve("captures")
        if (!Files.isDirectory(records)) return emptySet()
        return Files.list(records).use { entries -> entries.map { it.fileName.toString() }.toList().toSet() }
    }

    private class FailingRecordStore(controlRoot: Path, private val failAtWrite: Int) : RetainedCaptureStore(controlRoot) {
        private var writes = 0

        override fun writeRecordFile(recordDir: Path, captureId: String, body: ByteArray) {
            writes++
            if (writes == failAtWrite) throw IOException("the record write failed mid-commit")
            super.writeRecordFile(recordDir, captureId, body)
        }
    }

    private class UncertainIndexStore(controlRoot: Path) : RetainedCaptureStore(controlRoot) {
        override fun adoptionOf(
            blobDir: Path,
            sha256: String,
            openRecords: (Path) -> DirectoryStream<Path>,
        ): BlobAdoption = BlobAdoption.UNCERTAIN
    }

    private class StubbornRemovalStore(controlRoot: Path, private val stuck: Path) : RetainedCaptureStore(controlRoot) {
        override fun removePath(path: Path) {
            if (path == stuck) throw IOException("the store went away")
            super.removePath(path)
        }
    }

    @Test
    fun `commit publishes every staged entry`() {
        val store = store()
        val first = stageEntry("first.txt", "first-bytes", occupied = true)
        val second = stageEntry("second.txt", "shared-bytes", occupied = false)

        val outcome = assertInstanceOf(
            BatchResult.Committed::class.java,
            store.commitBatch(blobDir, listOf(first, second)),
        )

        assertEquals(listOf(first.captureId, second.captureId), outcome.captureIds)
        assertEquals(setOf(first.captureId, second.captureId), recordNames())
        for (entry in listOf(first, second)) {
            val read = assertInstanceOf(
                CapturedContentResult.Content::class.java,
                store.open(entry.captureId),
                "every committed identity resolves through the store",
            )
            assertEquals(entry.sha256, Sha256.ofBytes(read.bytes))
            assertEquals(
                entry.sha256,
                Sha256.ofFile(entry.visibleTarget),
                "the visible copy carries the committed bytes",
            )
            assertTrue(Files.notExists(entry.stagedVisible), "no staging survives the commitment")
        }
    }

    @Test
    fun `a record write failure withdraws the batch and restores the previous visible`() {
        val store = store()
        val oldBytes = "version-one".toByteArray()
        val oldSha = Sha256.ofBytes(oldBytes)
        Files.write(blobDir.resolve(oldSha), oldBytes)
        Files.writeString(artifactDir.resolve("a.txt"), "version-one")
        store.record(blobDir, "old-capture", "run-1", "stage-a", "a.txt", oldSha, oldBytes.size.toLong())
        val failing = FailingRecordStore(controlRoot, failAtWrite = 2)
        val first = stageEntry("a.txt", "version-two", occupied = true)
        val second = stageEntry("b.txt", "b-bytes", occupied = true)

        val outcome = assertInstanceOf(
            BatchResult.Withdrawn::class.java,
            failing.commitBatch(blobDir, listOf(first, second)),
            "the second record write fails: nothing of the batch may stay published",
        )

        assertEquals("the record write failed mid-commit", outcome.cause.message)
        assertTrue(outcome.cause.suppressed.isEmpty(), "every removal succeeded: ${outcome.cause.suppressed.toList()}")
        assertTrue(outcome.residue.isEmpty(), "nothing resisted the take-back: ${outcome.residue}")
        assertTrue(outcome.conserved.isEmpty(), "nothing was uncertain: ${outcome.conserved}")
        assertEquals(setOf("old-capture"), recordNames(), "the batch's own record is removed, the confirmed one stays")
        assertEquals(
            "version-one",
            Files.readString(artifactDir.resolve("a.txt")),
            "the previous visible is restored byte for byte",
        )
        assertTrue(
            Files.notExists(artifactDir.resolve("b.txt")),
            "the withdrawn visible never becomes readable",
        )
        val read = assertInstanceOf(
            CapturedContentResult.Content::class.java,
            store.open("old-capture"),
            "the confirmed capture still answers",
        )
        assertEquals(oldSha, Sha256.ofBytes(read.bytes))
        assertTrue(Files.notExists(first.stagedVisible) && Files.notExists(second.stagedVisible))
        assertTrue(Files.notExists(blobDir.resolve(first.sha256)), "the unadopted address goes back")
        assertTrue(Files.notExists(blobDir.resolve(second.sha256)), "the unadopted address goes back")
        assertTrue(Files.exists(blobDir.resolve(oldSha)), "the adopted address stays")
    }

    @Test
    fun `abandon keeps adopted blobs and takes back its own`() {
        val store = store()
        val adoptedBytes = "adopted".toByteArray()
        val adoptedSha = Sha256.ofBytes(adoptedBytes)
        Files.write(blobDir.resolve(adoptedSha), adoptedBytes)
        store.record(blobDir, "adopting-capture", "run-1", "stage-a", "shared.txt", adoptedSha, adoptedBytes.size.toLong())
        val own = stageEntry("own.txt", "own-bytes", occupied = true)
        val cause = IllegalStateException("the preparation failed")

        val takeBack = store.abandonBatch(blobDir, listOf(own), cause)

        assertTrue(takeBack.residue.isEmpty())
        assertTrue(takeBack.conserved.isEmpty(), "an adopted address is kept quietly, not as uncertain")
        assertTrue(cause.suppressed.isEmpty(), "a clean take-back adds nothing to the cause")
        assertTrue(Files.exists(blobDir.resolve(adoptedSha)), "the adopted address stays")
        assertTrue(Files.notExists(blobDir.resolve(own.sha256)), "its own address goes back")
        assertTrue(Files.notExists(own.stagedVisible), "its staging goes back")
        assertEquals("the preparation failed", cause.message, "the primary cause is never replaced")
    }

    @Test
    fun `an unreadable index conserves the blob and names it`() {
        val store = store()
        val bytes = "uncertain".toByteArray()
        val sha = Sha256.ofBytes(bytes)
        Files.createDirectories(blobDir.resolve("captures"))
        Files.write(blobDir.resolve(sha), bytes)
        val uncertain = UncertainIndexStore(controlRoot)
        val entry = stageEntry("u.txt", "uncertain", occupied = true)
        val cause = IllegalStateException("the preparation failed")

        assertEquals(
            BlobAdoption.UNCERTAIN,
            store.adoptionOf(blobDir, sha) { throw IOException("the index cannot be listed") },
            "an index that cannot be read answers uncertainty, never absence",
        )

        val takeBack = uncertain.abandonBatch(blobDir, listOf(entry), cause)

        assertTrue(takeBack.residue.isEmpty())
        assertEquals(listOf(blobDir.resolve(sha)), takeBack.conserved, "the uncertain address is conserved and named")
        assertTrue(Files.exists(blobDir.resolve(sha)), "the uncertain address stays readable")
    }

    @Test
    fun `abandon reports what it could not take back`() {
        val store = store()
        val entry = stageEntry("stuck.txt", "stuck-bytes", occupied = true)
        val stubborn = StubbornRemovalStore(controlRoot, entry.stagedVisible)
        val cause = IllegalStateException("the preparation failed")

        val takeBack = stubborn.abandonBatch(blobDir, listOf(entry), cause)

        assertEquals(listOf(entry.stagedVisible), takeBack.residue)
        assertEquals("the preparation failed", cause.message, "the primary cause is never replaced")
        assertEquals(1, cause.suppressed.size, "the cleanup failure attaches after the cause")
        assertEquals("the store went away", cause.suppressed.single().message)
        assertTrue(Files.exists(entry.stagedVisible), "what could not be removed is reported, not hidden")
    }

    @Test
    fun `concurrent commitments of one namespace never lose a record`() {
        val store = store()
        Files.write(blobDir.resolve(Sha256.ofText("shared")), "shared".toByteArray())
        val barrier = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        fun batch(tag: String) = listOf(
            stageEntry("$tag-one.txt", "shared", occupied = false),
            stageEntry("$tag-two.txt", "shared", occupied = false),
        )
        try {
            val futures = listOf("left", "right").map { tag ->
                executor.submit<BatchResult> {
                    barrier.await(30, TimeUnit.SECONDS)
                    store.commitBatch(blobDir, batch(tag))
                }
            }
            val outcomes = futures.map { it.get(30, TimeUnit.SECONDS) }
            val committed = outcomes.map { assertInstanceOf(BatchResult.Committed::class.java, it) }
            assertEquals(4, committed.flatMap { it.captureIds }.toSet().size, "four entries, four identities")
            assertEquals(4, recordNames().size, "four records under one namespace lock")
            for (id in committed.flatMap { it.captureIds }) {
                assertInstanceOf(
                    CapturedContentResult.Content::class.java,
                    store.open(id),
                    "every committed identity resolves",
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
