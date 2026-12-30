package dev.rubentxu.pipeline.v2.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path

/**
 * The training and the publishing of the shared class archive.
 *
 * ## The guarantee under trial
 *
 * That exactly one child trains the archive at a time, that the file that
 * child wrote is published over the archive and trains it, and that every way
 * of not publishing —nothing written, nothing there, a rename that fails—
 * gives the training turn back instead of closing the door: the next child is
 * free to train the archive again, and the archive is what it was.
 *
 * ## The capacity this serves
 *
 * The supervisor asks for the training file before a child starts and tells
 * the publisher to publish when the child ends. Every child that ends makes
 * that telling, including the ones that only read the archive, so telling it
 * to publish nothing must never give back a turn that is not its own.
 *
 * ## Why a double of the port and not a filesystem
 *
 * Because the rows are about the ORDER of the turn —claimed, published or
 * failed, claimed again— and a failure to rename is an ordering fact the row
 * states, not an accident of a filesystem it hopes for. The real filesystem
 * side of the same contract is walked by the service lane that starts real
 * children against a real archive.
 */
class ArchivePublisherTest {

    /** The file effects of the publisher under trial. */
    private val files = FakeArchiveFiles()

    /** The publisher under trial, over [files] and one shared archive. */
    private val publisher = ArchivePublisher(sharedArchive = "/archives/archive.jsa", files = files)

    @Test
    fun `the first child claims the training file and a second one only reads`() {
        val training = publisher.trainingArchiveFor("one")

        assertNotNull(training, "the first child trains the archive")
        assertEquals("archive.jsa.one.tmp", training?.fileName?.toString(), "the file is the child's own")
        assertNull(publisher.trainingArchiveFor("two"), "a second child only reads while one trains")
    }

    @Test
    fun `a service with no archive gives no training file`() {
        val withoutArchive = ArchivePublisher(sharedArchive = null, files = files)

        assertNull(withoutArchive.trainingArchiveFor("one"), "there is no archive to train")
        assertTrue(files.sizes.isEmpty(), "and no file is created")
        assertEquals(
            ArchivePublisher.PublishOutcome.Discarded,
            withoutArchive.publish(Path.of("/archives/archive.jsa.one.tmp")),
            "and nothing can be published into it",
        )
    }

    @Test
    fun `a written training file is published and trains the archive`() {
        val training = publisher.trainingArchiveFor("one") ?: error("the first child trains")
        files.sizes[training] = 128L

        val outcome = publisher.publish(training)

        assertEquals(ArchivePublisher.PublishOutcome.Published, outcome, "the written file is published")
        assertEquals(listOf(training to Path.of("/archives/archive.jsa")), files.moved, "over the archive")
        assertTrue(publisher.isTrained, "the archive is trained")
        assertTrue(publisher.awaitTrained(), "whoever waited for the training is told")
        assertTrue(publisher.awaitTrainingSettled(), "and the training episode is over")
        assertNull(publisher.trainingArchiveFor("two"), "a trained archive is only read")
    }

    @Test
    fun `publishing nothing does not give back the training turn`() {
        val training = publisher.trainingArchiveFor("one") ?: error("the first child trains")

        val outcome = publisher.publish(null)

        assertEquals(ArchivePublisher.PublishOutcome.Discarded, outcome, "nothing was trained by this child")
        assertNull(
            publisher.trainingArchiveFor("two"),
            "the turn still belongs to the child that is training",
        )
        assertFalse(publisher.isTrained, "and the archive is not trained")
    }

    @Test
    fun `an empty training file is discarded and gives the turn back`() {
        val training = publisher.trainingArchiveFor("one") ?: error("the first child trains")

        val outcome = publisher.publish(training)

        assertEquals(ArchivePublisher.PublishOutcome.Discarded, outcome, "an empty file is not an archive")
        assertEquals(listOf(training), files.deleted, "and the empty file is removed")
        assertFalse(publisher.isTrained, "the archive is not trained")
        assertNotNull(publisher.trainingArchiveFor("two"), "the next child is free to train it")
    }

    @Test
    fun `a missing training file is discarded and gives the turn back`() {
        val training = publisher.trainingArchiveFor("one") ?: error("the first child trains")
        files.sizes.remove(training)

        val outcome = publisher.publish(training)

        assertEquals(ArchivePublisher.PublishOutcome.Discarded, outcome, "a file that is not there publishes nothing")
        assertFalse(publisher.isTrained, "the archive is not trained")
        assertNotNull(publisher.trainingArchiveFor("two"), "the next child is free to train it")
    }

    @Test
    fun `a failed publish gives the training turn back`() {
        val training = publisher.trainingArchiveFor("one") ?: error("the first child trains")
        files.sizes[training] = 128L
        files.failMove = true

        assertThrows(IOException::class.java, { publisher.publish(training) }, "the failure travels to the caller")

        assertEquals(listOf(training), files.deleted, "the file that did not land is removed")
        assertFalse(publisher.isTrained, "the archive is not trained")
        files.failMove = false
        assertNotNull(
            publisher.trainingArchiveFor("two"),
            "a publish that failed frees the training turn for the next child",
        )
    }

    @Test
    fun `a training file that cannot be created gives the turn back`() {
        files.failCreate = true

        assertNull(publisher.trainingArchiveFor("one"), "a child whose file cannot be created does not train")

        files.failCreate = false
        assertNotNull(publisher.trainingArchiveFor("two"), "and the next child is free to try again")
    }

    /**
     * The file effects of the archive, in memory.
     *
     * A file is its size: created empty, written by whoever holds it, gone when
     * deleted or renamed. The failures are switched on by the row under trial,
     * so the row states the failure it means instead of arranging a filesystem
     * that happens to refuse.
     */
    private class FakeArchiveFiles : ArchiveFiles {

        /** The files that exist, by the size they hold. */
        val sizes = mutableMapOf<Path, Long>()

        /** The files deleted through the port, in order. */
        val deleted = mutableListOf<Path>()

        /** The renames the port was asked for, source to target. */
        val moved = mutableListOf<Pair<Path, Path>>()

        /** Whether creating a file fails. */
        var failCreate = false

        /** Whether renaming a file fails. */
        var failMove = false

        override fun createEmpty(file: Path) {
            if (failCreate) throw IOException("cannot create")
            sizes[file] = 0L
        }

        override fun hasContent(file: Path): Boolean = (sizes[file] ?: 0L) > 0L

        override fun moveOver(source: Path, target: Path) {
            if (failMove) throw IOException("cannot rename")
            moved.add(source to target)
            sizes[target] = sizes.remove(source) ?: 0L
        }

        override fun deleteQuietly(file: Path) {
            deleted.add(file)
            sizes.remove(file)
        }
    }
}
