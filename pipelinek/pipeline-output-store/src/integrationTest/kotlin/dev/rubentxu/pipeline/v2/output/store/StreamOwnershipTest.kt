package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputRefusal
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The guarantee: a stream directory has ONE owner, and every access to it runs under that
 * stream's guard.
 *
 * The capacity this serves: bytes that can be attributed. The plane files a stream under a
 * folded name and the fold is lossy, so two identities can land in one directory. The first
 * writer claims the directory and the record is written once; a second identity that folds to
 * the same name is refused and changes nothing on disk, because a directory holding two
 * identities' bytes could attribute neither afterwards. Readers get the mirror answer: the
 * bytes of a foreign stream are refused, never served.
 *
 * ## Why this is an integration test
 * The ownership rule itself — what an absent, matching or foreign record means — is pure and
 * covered by `StreamDirectoryOwnershipTest`. What is under trial here is the performance of
 * that rule against a real directory: the record is written atomically, a refused claim leaves
 * the directory exactly as it found it, and the guard taken through [StreamOwnership] is the
 * same exclusion the shared [StreamLocks] registry holds. The only fake is none at all: a real
 * temporary root, the real ownership object and the real lock registry, composed as the store
 * composes them.
 */
class StreamOwnershipTest {

    @TempDir
    lateinit var root: Path

    private val locks = StreamLocks()
    private lateinit var ownership: StreamOwnership

    private val owner = OutputStreamId("run/op/stdout")

    /** A different identity that folds to the very same directory name as [owner]. */
    private val colliding = OutputStreamId("run_op_stdout")

    @BeforeEach
    fun buildOwnership() {
        ownership = StreamOwnership(root, locks)
    }

    @Test
    fun `the layout of a stream and of its directory are the same shape`() {
        val layout = ownership.layout(owner)

        assertEquals(
            ownership.streamRoot().resolve(ownership.streamKey(owner)),
            layout.streamDir,
            "the directory of a stream is its canonical key under the streams root",
        )
        assertEquals(
            layout,
            ownership.layoutFor(layout.streamDir),
            "reaching a stream by its directory — as retention and recovery do — names the same files",
        )
        assertEquals(
            layout.streamDir.fileName.toString(),
            ownership.streamKey(owner),
            "the lock key and the directory name are one fold: a writer and a pass that reaches " +
                "the directory by name contend for the same exclusion",
        )
        assertEquals(
            ownership.streamKey(owner),
            ownership.streamKey(colliding),
            "two identities that fold together share a directory, and therefore share its guard",
        )
    }

    @Test
    fun `the first writer claims the directory and the record is written once`() {
        val layout = ownership.layout(owner)
        Files.createDirectories(layout.streamDir)
        assertNull(ownership.recordedOwner(layout), "a directory nobody claimed names nobody")

        ownership.claim(layout, owner)

        assertEquals(
            owner.value,
            ownership.recordedOwner(layout),
            "the claim records the identity the bytes belong to, beside the bytes",
        )
        assertNull(
            ownership.foreignRefusal(layout, owner),
            "the owner reads its own directory without refusal",
        )

        ownership.claim(layout, owner)

        assertEquals(
            owner.value,
            Files.readString(layout.ownerRecord),
            "a second claim by the owner leaves the one record alone",
        )
    }

    @Test
    fun `a foreign claimant is refused and does not rewrite the directory`() {
        val layout = ownership.layout(owner)
        Files.createDirectories(layout.streamDir)
        ownership.claim(layout, owner)
        val before = Files.newDirectoryStream(layout.streamDir).use { entries ->
            entries.map { it.fileName.toString() }.sorted()
        }

        val refusal = assertThrows(StreamDirectoryOwnedByAnotherIdentity::class.java) {
            ownership.claim(layout, colliding)
        }

        assertEquals(owner.value, refusal.owner, "the refusal names the identity that owns the bytes")
        assertEquals(colliding.value, refusal.claimer, "the refusal names the identity that was refused")
        assertEquals(
            OutputRefusal.ForeignStream(expected = colliding, actual = owner),
            ownership.foreignRefusal(layout, colliding),
            "a reader of the foreign identity is refused its neighbour's bytes, naming both",
        )
        assertEquals(
            owner.value,
            Files.readString(layout.ownerRecord),
            "the refused claim did not rewrite the owner record",
        )
        val after = Files.newDirectoryStream(layout.streamDir).use { entries ->
            entries.map { it.fileName.toString() }.sorted()
        }
        assertEquals(
            before,
            after,
            "the refused claim left the directory exactly as it found it: no record, no debris",
        )
    }

    @Test
    fun `the guard holds until its holder releases it, for every identity of the directory`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempting = CountDownLatch(1)
        val contenderDone = CountDownLatch(1)

        val holder = Thread {
            ownership.withLock(owner) {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        val contender = Thread {
            attempting.countDown()
            ownership.withLock(colliding) { contenderDone.countDown() }
        }

        holder.start()
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS), "the holder took the guard of the directory")
            assertEquals(1, locks.heldStreams, "the registry holds the one exclusion of this directory")

            contender.start()
            assertTrue(attempting.await(10, TimeUnit.SECONDS), "the contender reached for the same guard")
            assertFalse(
                contenderDone.await(300, TimeUnit.MILLISECONDS),
                "the contender cannot enter while the guard is held: it folds to the same " +
                    "directory, so it waits for the same exclusion",
            )
        } finally {
            release.countDown()
        }
        assertTrue(
            contenderDone.await(10, TimeUnit.SECONDS),
            "once the holder releases, the contender runs under the guard",
        )
        holder.join(10_000)
        contender.join(10_000)
        assertEquals(0, locks.heldStreams, "no exclusion outlives the work it guarded")
    }
}
