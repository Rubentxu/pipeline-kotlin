package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.DirectoryStream
import java.nio.file.NoSuchFileException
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
 * - A commitment that never starts still takes back what preparation staged:
 *   the withdrawal names what it could not remove, never empty residues.
 * - A batch whose backup cleanup fails stays committed: every identity resolves,
 *   the leftovers are declared as pending, and no failure is announced.
 * - An adopted address is never taken back, and an address no readable index
 *   proves unowned is conserved and named — never removed on suspicion. One
 *   index entry that cannot be read is uncertainty, not a skipped entry.
 * - An address an attempt occupied but never registered is released by adoption:
 *   adopted stays, uncertain is conserved, unowned goes back, and a removal
 *   that fails travels after the cause.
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

    private class BackupStuckStore(controlRoot: Path) : RetainedCaptureStore(controlRoot) {
        override fun removePath(path: Path) {
            if (path.fileName.toString().startsWith(".backup-")) throw IOException("the store went away")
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
    fun `a commitment that never starts takes its staging back`() {
        val store = store()
        val entry = stageEntry("a.txt", "a-bytes", occupied = false)
        val missing = tempDir.resolve("no-such-zone").resolve("_blobs")

        val outcome = assertInstanceOf(
            BatchResult.Withdrawn::class.java,
            store.commitBatch(missing, listOf(entry)),
            "a batch whose zone cannot be prepared commits nothing",
        )

        assertTrue(outcome.cause is NoSuchFileException, "the missing zone stops the commitment: ${outcome.cause}")
        assertTrue(outcome.residue.isEmpty(), "nothing resisted the take-back: ${outcome.residue}")
        assertTrue(outcome.conserved.isEmpty(), "nothing was uncertain: ${outcome.conserved}")
        assertTrue(Files.notExists(entry.stagedVisible), "staging never survives a withdrawal")
        assertTrue(recordNames().isEmpty(), "no record names a batch that never started")
    }

    @Test
    fun `a commitment that never starts names what its take-back could not remove`() {
        val entry = stageEntry("a.txt", "a-bytes", occupied = false)
        val stubborn = StubbornRemovalStore(controlRoot, entry.stagedVisible)
        val missing = tempDir.resolve("no-such-zone").resolve("_blobs")

        val outcome = assertInstanceOf(
            BatchResult.Withdrawn::class.java,
            stubborn.commitBatch(missing, listOf(entry)),
        )

        assertTrue(outcome.cause is NoSuchFileException, "the missing zone stops the commitment: ${outcome.cause}")
        assertEquals(listOf(entry.stagedVisible), outcome.residue)
        assertEquals(1, outcome.cause.suppressed.size, "the cleanup failure attaches after the cause")
        assertEquals("the store went away", outcome.cause.suppressed.single().message)
        assertTrue(Files.exists(entry.stagedVisible), "what could not be removed is reported, not hidden")
    }

    @Test
    fun `a backup that resists cleanup commits with the leftovers declared`() {
        val store = store()
        val oldBytes = "version-one".toByteArray()
        val oldSha = Sha256.ofBytes(oldBytes)
        Files.write(blobDir.resolve(oldSha), oldBytes)
        Files.writeString(artifactDir.resolve("a.txt"), "version-one")
        store.record(blobDir, "old-capture", "run-1", "stage-a", "a.txt", oldSha, oldBytes.size.toLong())
        val stuck = BackupStuckStore(controlRoot)
        val first = stageEntry("a.txt", "version-two", occupied = true)
        val second = stageEntry("b.txt", "b-bytes", occupied = true)

        val outcome = assertInstanceOf(
            BatchResult.CommittedWithPendingCleanup::class.java,
            stuck.commitBatch(blobDir, listOf(first, second)),
            "the commitment already wrote every record: a later cleanup must not unpublish it",
        )

        assertEquals(listOf(first.captureId, second.captureId), outcome.captureIds)
        assertEquals(1, outcome.residue.size, "the one stashed previous visible stayed behind")
        assertTrue(outcome.residue.single().fileName.toString().startsWith(".backup-"))
        assertTrue(Files.exists(outcome.residue.single()), "the leftover stays on disk, named")
        assertEquals("the store went away", outcome.cleanupCause.message)
        assertEquals(
            setOf("old-capture", first.captureId, second.captureId),
            recordNames(),
            "the batch records stay next to the confirmed one",
        )
        assertEquals(
            "version-two",
            Files.readString(artifactDir.resolve("a.txt")),
            "the visible carries the committed bytes",
        )
        for (entry in listOf(first, second)) {
            assertInstanceOf(
                CapturedContentResult.Content::class.java,
                store.open(entry.captureId),
                "every committed identity resolves",
            )
        }
    }

    @Test
    fun `release takes back only an unowned address`() {
        val store = store()
        val own = stageEntry("own.txt", "own-bytes", occupied = true)
        val cause = IllegalStateException("the preparation failed")

        val takeBack = store.releaseOccupied(blobDir, blobDir.resolve(own.sha256), cause)

        assertTrue(takeBack.residue.isEmpty())
        assertTrue(takeBack.conserved.isEmpty())
        assertTrue(cause.suppressed.isEmpty(), "a clean release adds nothing to the cause")
        assertTrue(Files.notExists(blobDir.resolve(own.sha256)), "the unowned address goes back")
        assertTrue(Files.exists(own.stagedVisible), "the release covers the address, never the staging")
    }

    @Test
    fun `release keeps an adopted address`() {
        val store = store()
        val adoptedBytes = "adopted".toByteArray()
        val adoptedSha = Sha256.ofBytes(adoptedBytes)
        Files.write(blobDir.resolve(adoptedSha), adoptedBytes)
        store.record(blobDir, "adopting-capture", "run-1", "stage-a", "shared.txt", adoptedSha, adoptedBytes.size.toLong())
        val cause = IllegalStateException("the preparation failed")

        val takeBack = store.releaseOccupied(blobDir, blobDir.resolve(adoptedSha), cause)

        assertTrue(takeBack.residue.isEmpty())
        assertTrue(takeBack.conserved.isEmpty(), "an adopted address is kept quietly, not as uncertain")
        assertTrue(cause.suppressed.isEmpty())
        assertTrue(Files.exists(blobDir.resolve(adoptedSha)), "the adopted address stays readable")
    }

    @Test
    fun `release conserves an address the index cannot prove unowned`() {
        val uncertain = UncertainIndexStore(controlRoot)
        val entry = stageEntry("u.txt", "uncertain", occupied = true)
        val cause = IllegalStateException("the preparation failed")

        val takeBack = uncertain.releaseOccupied(blobDir, blobDir.resolve(entry.sha256), cause)

        assertTrue(takeBack.residue.isEmpty())
        assertEquals(listOf(blobDir.resolve(entry.sha256)), takeBack.conserved)
        assertTrue(Files.exists(blobDir.resolve(entry.sha256)), "the uncertain address stays readable")
    }

    @Test
    fun `release reports an address it could not take back`() {
        val entry = stageEntry("stuck.txt", "stuck-bytes", occupied = true)
        val stubborn = StubbornRemovalStore(controlRoot, blobDir.resolve(entry.sha256))
        val cause = IllegalStateException("the preparation failed")

        val takeBack = stubborn.releaseOccupied(blobDir, blobDir.resolve(entry.sha256), cause)

        assertEquals(listOf(blobDir.resolve(entry.sha256)), takeBack.residue)
        assertEquals(1, cause.suppressed.size, "the cleanup failure attaches after the cause")
        assertEquals("the store went away", cause.suppressed.single().message)
        assertTrue(Files.exists(blobDir.resolve(entry.sha256)))
    }

    @Test
    fun `an index entry that cannot be read conserves every swept address`() {
        val store = store()
        val bytes = "lonely".toByteArray()
        val sha = Sha256.ofBytes(bytes)
        Files.createDirectories(blobDir.resolve("captures"))
        Files.write(blobDir.resolve(sha), bytes)
        Files.write(blobDir.resolve("captures/unreadable-record"), ByteArray(65_537) { 7 })

        assertEquals(
            BlobAdoption.UNCERTAIN,
            store.adoptionOf(blobDir, sha),
            "one unreadable entry may name the address: skipping it would remove on suspicion",
        )

        val entry = stageEntry("lonely.txt", "lonely", occupied = true)
        val cause = IllegalStateException("the preparation failed")
        val takeBack = store.abandonBatch(blobDir, listOf(entry), cause)

        assertTrue(takeBack.residue.isEmpty())
        assertEquals(listOf(blobDir.resolve(sha)), takeBack.conserved)
        assertTrue(Files.exists(blobDir.resolve(sha)), "uncertainty conserves")
    }

    @Test
    fun `abandon reports what it could not take back`() {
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
    fun `a release racing a commitment never disagrees about one address`() {
        // The two operations serialize on the namespace lock, so only two orders exist:
        // the commitment records first and the release then keeps the adopted address, or
        // the release takes back the unowned address and the commitment then withdraws
        // instead of recording bytes that are gone. Either way no record names a missing
        // blob and no adopted address is taken back — the store never holds the two
        // incompatible answers at once.
        val store = store()
        val rounds = 50
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(rounds) { round ->
                val entry = stageEntry("race-$round.txt", "racing-bytes-$round", occupied = true)
                val blob = blobDir.resolve(entry.sha256)
                val barrier = CyclicBarrier(2)
                val committed = executor.submit<BatchResult> {
                    barrier.await(30, TimeUnit.SECONDS)
                    store.commitBatch(blobDir, listOf(entry))
                }
                val released = executor.submit<BatchTakeBack> {
                    barrier.await(30, TimeUnit.SECONDS)
                    store.releaseOccupied(blobDir, blob, IllegalStateException("the preparation failed"))
                }
                val outcome = committed.get(30, TimeUnit.SECONDS)
                val takeBack = released.get(30, TimeUnit.SECONDS)
                val recorded = entry.captureId in recordNames()
                if (recorded) {
                    assertInstanceOf(
                        BatchResult.Committed::class.java,
                        outcome,
                        "a recorded batch committed in round $round",
                    )
                    assertTrue(Files.exists(blob), "the adopted address stays readable in round $round")
                    assertInstanceOf(
                        CapturedContentResult.Content::class.java,
                        store.open(entry.captureId),
                        "the recorded identity resolves in round $round",
                    )
                } else {
                    assertInstanceOf(
                        BatchResult.Withdrawn::class.java,
                        outcome,
                        "an unrecorded batch withdrew in round $round",
                    )
                    assertTrue(Files.notExists(blob), "the unowned address went back in round $round")
                }
                assertTrue(takeBack.residue.isEmpty(), "nothing resisted the release in round $round")
                assertTrue(takeBack.conserved.isEmpty(), "no index doubt in round $round")
            }
        } finally {
            executor.shutdownNow()
        }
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
