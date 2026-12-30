package dev.rubentxu.pipeline.v2.application

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The training and the publishing of the shared class archive.
 *
 * ## Why one child trains the archive
 *
 * Because the archive is a record of the classes a JVM loaded, and the only
 * process that loads the Kotlin compiler is the child that compiles a script:
 * the service never compiles. The child that compiles therefore writes the
 * archive at its exit, and the children that follow read it. There is only one
 * such child at a time —the archive is a hundred megabytes, and a service with
 * four children training at once would write four archives to learn one thing—
 * and a child that arrives while another one trains, or after the archive is
 * trained, only reads it.
 *
 * ## Why the file the child writes is its own
 *
 * Because the child writes it at its exit, and a reader that finds the archive
 * half written finds a JVM that refuses to start. The training child writes a
 * file of its own, created before it starts —a JVM refuses to start when it
 * cannot write the archive it was told to write— and publishing renames it over
 * the archive. The rename is atomic, so a reader sees the old archive or the new
 * one, never a file that is being written.
 *
 * ## Why a failure gives the training turn back
 *
 * Because the training flag is about the TRAINING and not about the archive: a
 * child that died before writing, a file with nothing in it, or a rename that
 * failed leave the archive as it was, and the next child is free to train it.
 * The archive is a cache, and a cache that nobody fills is a slow start, not a
 * broken service. Publishing therefore always gives the turn back, and only a
 * rename that landed marks the archive trained.
 *
 * ## Why publishing nothing changes nothing
 *
 * Every child that ends asks to publish what it trained, and a child that only
 * read the archive trained nothing: publishing a null file is told apart from
 * publishing an empty one, because the first must not give back a turn that
 * belongs to the child still training.
 *
 * The state —whether a child is training, and whether the archive is already
 * trained— is read together under one lock, and the file effects go through the
 * narrow [ArchiveFiles] port, so a test can fail a rename and watch the turn
 * come back without a filesystem in between.
 *
 * The shared archive is a VALUE the composition already read —the same one the
 * children map— or null when the distribution has none, and then no child ever
 * trains it.
 */
internal class ArchivePublisher(
    private val sharedArchive: String?,
    private val files: ArchiveFiles = NioArchiveFiles,
) {

    /** What publishing a training file came to. */
    internal enum class PublishOutcome {
        /** The file was renamed over the archive: the archive is trained. */
        Published,

        /** Nothing was published, and the archive is what it was. */
        Discarded,
    }

    /** The lock that guards the training state below. */
    private val lock = Any()

    /** Whether a child is writing the shared class archive right now. Guarded by [lock]. */
    private var training = false

    /** Whether the shared class archive was published. Guarded by [lock]. */
    private var trained = false

    /**
     * Whether the archive of the distribution is already trained.
     *
     * The fact matters to whoever waits for the training to be over: the archive
     * is published a moment BEFORE this flag is set, and a reader that started a
     * run in that window would ask a child to train an archive that is already
     * trained.
     */
    val isTrained: Boolean
        get() = synchronized(lock) { trained }

    /**
     * The file the child that TRAINS the shared class archive writes it to, or
     * null when this child does not train it.
     *
     * The file is created empty, before the child starts, so a child that cannot
     * be launched is a run that does not start and an archive that cannot be
     * written is a slow start. A failure to create it gives the training turn
     * straight back: this child does not train, and the next one is free to try.
     */
    fun trainingArchiveFor(supervisionId: String): Path? {
        val archive = sharedArchive ?: return null
        synchronized(lock) {
            // The archive is trained once: a child that arrives when the
            // archive is already trained reads it, and a child that arrives
            // while another one trains it reads it too.
            if (trained || training) return null
            training = true
        }
        val target = Path.of(archive)
        val temporary = target.resolveSibling(target.fileName.toString() + "." + supervisionId + ".tmp")
        return try {
            files.createEmpty(temporary)
            temporary
        } catch (_: Exception) {
            synchronized(lock) { training = false }
            null
        }
    }

    /**
     * Publishes [trainingFile], the file the training child wrote, over the archive.
     *
     * An empty or missing file is not an archive —the child creates it before it
     * starts, and a child that died before it wrote leaves it empty— so it is
     * discarded and the archive is left as it was. A null file is the child that
     * only read the archive, and changes nothing at all.
     *
     * A failure of the rename itself is not absorbed here beyond removing the
     * file: it travels to the closing step that called, which tells it as a
     * cleanup diagnosis, because publishing was attempted and it did not land.
     * Either way the training turn is given back, so a failed publish never
     * closes the door forever.
     *
     * @return [PublishOutcome.Published] when the file was renamed over the
     *   archive, [PublishOutcome.Discarded] when nothing was published.
     */
    fun publish(trainingFile: Path?): PublishOutcome {
        val file = trainingFile ?: return PublishOutcome.Discarded
        val archive = sharedArchive ?: return PublishOutcome.Discarded
        return try {
            if (!files.hasContent(file)) {
                files.deleteQuietly(file)
                PublishOutcome.Discarded
            } else {
                files.moveOver(file, Path.of(archive))
                synchronized(lock) { trained = true }
                PublishOutcome.Published
            }
        } catch (failure: Exception) {
            files.deleteQuietly(file)
            throw failure
        } finally {
            synchronized(lock) { training = false }
        }
    }

    /**
     * Waits until the archive is trained. The flag is set after the archive is
     * published, so the file already holds what the training child wrote.
     * False when the bound of slices runs out first.
     */
    fun awaitTrained(): Boolean = awaitMonitorState(lock) { trained }

    /**
     * Waits until the training episode is over: the archive published, or the
     * child gone and its file removed. False when the bound of slices runs out.
     */
    fun awaitTrainingSettled(): Boolean = awaitMonitorState(lock) { !training }
}

/**
 * The file effects the training and the publishing of the shared archive need.
 *
 * Nothing more: creating the empty file a training child starts from, telling
 * whether a file holds an archive, renaming one file over another, and
 * deleting without a word. The failures of the telling and the renaming
 * travel as the exceptions they are; the deleting never fails out loud,
 * because a leftover temporary file is not a fact anybody has to keep.
 */
internal interface ArchiveFiles {

    /** Creates [file] empty. Fails when the file cannot be created. */
    fun createEmpty(file: Path)

    /** Whether [file] exists and holds anything. */
    fun hasContent(file: Path): Boolean

    /** Renames [source] over [target], replacing what was there. */
    fun moveOver(source: Path, target: Path)

    /** Deletes [file] when it exists, and says nothing about it. */
    fun deleteQuietly(file: Path)
}

/** The [ArchiveFiles] over the real filesystem. */
internal object NioArchiveFiles : ArchiveFiles {

    override fun createEmpty(file: Path) {
        Files.write(file, ByteArray(0))
    }

    override fun hasContent(file: Path): Boolean = Files.exists(file) && Files.size(file) > 0L

    override fun moveOver(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            // A filesystem that cannot rename atomically still renames: the
            // move without the flag is a rename on the same filesystem.
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun deleteQuietly(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (_: Exception) {
            // Nothing to do.
        }
    }
}
