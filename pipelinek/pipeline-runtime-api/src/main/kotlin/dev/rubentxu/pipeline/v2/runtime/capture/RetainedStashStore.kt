package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.SecureDirectoryStream
import java.nio.channels.Channels
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

/**
 * The run-scoped stash store of a retained control root, readable by generation.
 *
 * A stash publishes each capture of a name as an immutable generation: a directory holding
 * the captured tree and the record of what the capture stored — one row per file, with its
 * path, its digest and its size. This store resolves a [StashGenerationId] to that
 * generation and hands out its files only when the tree is exactly what the record names:
 * every recorded file present, as a regular file, with the recorded size and digest, and no
 * file the record does not name. Anything else is a typed refusal, so a consumer never
 * receives a partial or altered generation.
 *
 * The location is derived from the identity and checked, not trusted: an identity whose run
 * id or name is not a single path segment names no location, and a generation that resolves
 * outside the store through a link is refused. Nothing is followed through a final symbolic
 * link, and the bytes delivered are the bytes that were digested.
 *
 * The store only reads. The runtime that ran the stash is the one that writes generations;
 * this class neither creates nor repairs them.
 */
class RetainedStashStore(private val controlRoot: Path) : StashGenerationReadPort, StashGenerationStreamReadPort {
    private var afterRootOpened: () -> Unit = {}

    internal constructor(controlRoot: Path, afterRootOpened: () -> Unit) : this(controlRoot) {
        this.afterRootOpened = afterRootOpened
    }

    override fun openGenerationStream(id: StashGenerationId): StashGenerationStreamResult {
        fun refused(refusal: StashGenerationRefusal) = StashGenerationStreamResult.Refused(refusal)
        fun unreadable(detail: String) = refused(StashGenerationRefusal.Unreadable(id, detail))
        if (!namesALocation(id)) return refused(StashGenerationRefusal.UnknownGeneration(id))
        var anchor: RootAnchor? = null
        try {
            anchor = try {
                RootAnchor(openControlRoot())
            } catch (e: java.nio.file.NoSuchFileException) {
                return refused(StashGenerationRefusal.UnknownGeneration(id))
            }
            val heldRoot = anchor
            afterRootOpened()
            val files = heldRoot.files(id)
            val result = StashGenerationStreamResult.Content(id, files) { heldRoot.close() }
            anchor = null
            return result
        } catch (e: MissingGeneration) {
            return refused(StashGenerationRefusal.UnknownGeneration(id))
        } catch (e: IOException) {
            return unreadable(e.message ?: "unreadable")
        } catch (e: UnsupportedOperationException) {
            return unreadable("the file store cannot read without following links")
        } finally {
            anchor?.close()
        }
    }

    override fun open(id: StashGenerationId): StashGenerationResult {
        if (!namesALocation(id)) return refused(StashGenerationRefusal.UnknownGeneration(id))
        return try {
            val generation = locate(id)
            when (generation) {
                is Located.Absent -> refused(StashGenerationRefusal.UnknownGeneration(id))
                is Located.Refused -> refused(StashGenerationRefusal.Unreadable(id, generation.detail))
                is Located.Found -> readGeneration(id, generation.dir)
            }
        } catch (e: IOException) {
            refused(StashGenerationRefusal.Unreadable(id, e.message ?: "unreadable"))
        } catch (e: UnsupportedOperationException) {
            refused(StashGenerationRefusal.Unreadable(id, "the file store cannot read without following links"))
        }
    }

    private fun openControlRoot(): SecureDirectoryStream<Path> {
        val absolute = controlRoot.toAbsolutePath().normalize()
        val first = Files.newDirectoryStream(absolute.root)
        var current = first as? SecureDirectoryStream<Path> ?: run {
            first.close()
            throw IOException("the file store cannot anchor retained reads")
        }
        try {
            for (segment in absolute) {
                val next = current.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS)
                try {
                    current.close()
                } catch (failure: Throwable) {
                    next.close()
                    throw failure
                }
                current = next
            }
            return current
        } catch (failure: Throwable) {
            try { current.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            throw failure
        }
    }

    private inner class RootAnchor(private val root: SecureDirectoryStream<Path>) : java.io.Closeable {
        private var closed = false
        private var snapshot: SecureDirectoryStream<Path>? = null

        @Synchronized
        fun files(id: StashGenerationId): List<StashStreamFile> {
            if (closed) throw IOException("the generation is closed")
            val segments = listOf(STASHES_DIR, id.runId, id.name, GENERATION_PREFIX + id.generation)
            return withDirectories(root, segments) { generation ->
                val record = generation.newByteChannel(
                    Path.of(RECORD_FILE_NAME), setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
                ).use { channel ->
                    val size = channel.size()
                    if (size > MAX_RECORD_BYTES) throw IOException("the record of the generation exceeds $MAX_RECORD_BYTES bytes")
                    val buffer = ByteBuffer.allocate(size.toInt())
                    while (buffer.hasRemaining()) if (channel.read(buffer) < 0) break
                    String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8)
                }
                val rows = when (val parsed = parseRecord(id, record)) {
                    is ParsedRecord.Malformed -> throw IOException("the record of the generation is malformed: ${parsed.detail}")
                    is ParsedRecord.Rows -> parsed.rows
                }
                val missing = rows.associateBy { it.relPath }.toMutableMap()
                val executable = mutableMapOf<String, Boolean>()
                val tree = generation.newDirectoryStream(Path.of(TREE_DIR), LinkOption.NOFOLLOW_LINKS)
                snapshot = tree
                inventory(tree, "", missing, executable)
                if (missing.isNotEmpty()) throw IOException("the tree misses '${missing.keys.first()}'")
                rows.map { row ->
                    StashStreamFile(row.relPath, row.sha256, row.sizeBytes, executable.getValue(row.relPath)) {
                        open(row)
                    }
                }
            }
        }

        private fun inventory(
            directory: SecureDirectoryStream<Path>,
            prefix: String,
            missing: MutableMap<String, Row>,
            executable: MutableMap<String, Boolean>,
        ) {
            for (entry in directory) {
                val name = entry.fileName
                val relPath = if (prefix.isEmpty()) name.toString() else "$prefix/$name"
                val view = directory.getFileAttributeView(
                    name, java.nio.file.attribute.BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
                ) ?: throw IOException("cannot inspect '$relPath'")
                val attrs = view.readAttributes()
                when {
                    attrs.isDirectory -> directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use {
                        inventory(it, relPath, missing, executable)
                    }
                    attrs.isRegularFile -> {
                        if (missing.remove(relPath) == null) throw IOException("the tree holds unrecorded '$relPath'")
                        val posix = directory.getFileAttributeView(
                            name, java.nio.file.attribute.PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
                        )
                        executable[relPath] = posix?.readAttributes()?.permissions()?.contains(PosixFilePermission.OWNER_EXECUTE) ?: false
                    }
                    else -> throw IOException("the tree holds '$relPath', which is not a regular file")
                }
            }
        }

        private fun <T> withDirectories(
            directory: SecureDirectoryStream<Path>, segments: List<String>, action: (SecureDirectoryStream<Path>) -> T,
        ): T {
            if (segments.isEmpty()) return action(directory)
            val next = try {
                directory.newDirectoryStream(Path.of(segments.first()), LinkOption.NOFOLLOW_LINKS)
            } catch (e: java.nio.file.NoSuchFileException) {
                throw MissingGeneration()
            }
            return next.use { withDirectories(it, segments.drop(1), action) }
        }

        @Synchronized
        fun open(row: Row): java.io.InputStream {
            if (closed) throw IOException("the generation is closed")
            return openRetainedFile(snapshot ?: throw IOException("the generation has no snapshot"), row)
        }

        @Synchronized
        override fun close() {
            if (!closed) {
                closed = true
                try {
                    snapshot?.close()
                } finally {
                    root.close()
                }
            }
        }
    }

    private fun openRetainedFile(root: SecureDirectoryStream<Path>, row: Row): java.io.InputStream {
        val segments = row.relPath.split('/')
        if (segments.any { !isSingleSegment(it) }) throw IOException("the retained file has an unsafe path")
        val opened = ArrayList<java.nio.file.DirectoryStream<Path>>()
        var channel: java.nio.channels.SeekableByteChannel? = null
        try {
            var directory = root
            for (segment in segments.dropLast(1)) {
                val next = directory.newDirectoryStream(Path.of(segment), LinkOption.NOFOLLOW_LINKS)
                opened.add(next)
                directory = next
            }
            channel = directory.newByteChannel(
                Path.of(segments.last()), setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
            )
            if (channel.size() != row.sizeBytes) throw IOException("'${row.relPath}' size differs from the record")
            while (opened.isNotEmpty()) opened.removeAt(opened.lastIndex).close()
            val stream = VerifiedRetainedInputStream(Channels.newInputStream(channel), row.sizeBytes, row.sha256)
            channel = null
            return stream
        } finally {
            try {
                channel?.close()
            } finally {
                for (directory in opened.asReversed()) runCatching { directory.close() }
            }
        }
    }

    private fun locate(id: StashGenerationId): Located {
        val store = controlRoot.resolve(STASHES_DIR)
        if (!Files.isDirectory(store, LinkOption.NOFOLLOW_LINKS)) return Located.Absent
        val generationDir = store.resolve(id.runId).resolve(id.name).resolve(GENERATION_PREFIX + id.generation)
        if (!Files.exists(generationDir, LinkOption.NOFOLLOW_LINKS)) return Located.Absent
        if (!Files.isDirectory(generationDir, LinkOption.NOFOLLOW_LINKS)) {
            return Located.Refused("the generation is not a directory")
        }
        if (!generationDir.toRealPath().startsWith(store.toRealPath())) {
            return Located.Refused("the generation resolves outside the stash store")
        }
        return Located.Found(generationDir)
    }

    private fun readGeneration(id: StashGenerationId, generationDir: Path): StashGenerationResult {
        val recordFile = generationDir.resolve(RECORD_FILE_NAME)
        if (!Files.isRegularFile(recordFile, LinkOption.NOFOLLOW_LINKS)) {
            return unreadable(id, "the generation carries no record: its capture never completed")
        }
        val rows = when (val parsed = parseRecord(id, readSmall(recordFile))) {
            is ParsedRecord.Malformed -> return unreadable(id, "the record of the generation is malformed: ${parsed.detail}")
            is ParsedRecord.Rows -> parsed.rows
        }
        val total = rows.sumOf { it.sizeBytes }
        if (total > StashGenerationReadPort.MAX_READ_BACK_BYTES) {
            return unreadable(
                id,
                "the generation names $total bytes, over the read-back ceiling of " +
                    "${StashGenerationReadPort.MAX_READ_BACK_BYTES}",
            )
        }
        val tree = generationDir.resolve(TREE_DIR)
        if (!Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS)) {
            return unreadable(id, "the generation carries no captured tree")
        }
        treeMismatch(tree, rows)?.let { return unreadable(id, it) }
        val files = ArrayList<StashFileContent>(rows.size)
        for (row in rows) {
            when (val read = readVerified(id, tree.resolve(row.relPath), row)) {
                is FileRead.Verified -> files.add(read.content)
                is FileRead.Refused -> return refused(read.refusal)
            }
        }
        return StashGenerationResult.Content(id, files)
    }

    /**
     * Why the captured tree is not exactly the set of files the record names, or null when it
     * is. The tree is walked without following links, so a link planted in it is a node that is
     * not a regular file, and refused as such.
     */
    private fun treeMismatch(tree: Path, rows: List<Row>): String? {
        val missing = rows.mapTo(mutableSetOf()) { it.relPath }
        Files.walk(tree).use { stream ->
            for (node in stream) {
                if (node == tree) continue
                val attributes = Files.readAttributes(node, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val relPath = tree.relativize(node).joinToString(PATH_SEPARATOR)
                when {
                    attributes.isDirectory -> Unit
                    attributes.isRegularFile -> if (!missing.remove(relPath)) {
                        return "the tree holds '$relPath', which the record does not name"
                    }
                    else -> return "the tree holds '$relPath', which is not a regular file"
                }
            }
        }
        missing.minOrNull()?.let { return "the tree misses '$it', which the record names" }
        return null
    }

    private fun readVerified(id: StashGenerationId, file: Path, row: Row): FileRead {
        val bytes = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val stored = channel.size()
            if (stored != row.sizeBytes) {
                return FileRead.Refused(
                    StashGenerationRefusal.Unreadable(
                        id,
                        "'${row.relPath}' holds $stored bytes, the record names ${row.sizeBytes}",
                    ),
                )
            }
            val buffer = ByteBuffer.allocate(row.sizeBytes.toInt())
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    return FileRead.Refused(
                        StashGenerationRefusal.Unreadable(id, "'${row.relPath}' yielded fewer bytes than recorded"),
                    )
                }
            }
            buffer.array()
        }
        val actual = Sha256.ofBytes(bytes)
        if (actual != row.sha256) {
            return FileRead.Refused(StashGenerationRefusal.Diverged(id, row.relPath, row.sha256, actual))
        }
        return FileRead.Verified(StashFileContent(row.relPath, row.sha256, isExecutable(file), bytes))
    }

    private fun isExecutable(file: Path): Boolean =
        try {
            PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)
        } catch (e: UnsupportedOperationException) {
            false
        }

    private fun readSmall(path: Path): String =
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size > MAX_RECORD_BYTES) throw IOException("the record of the generation exceeds $MAX_RECORD_BYTES bytes")
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) break
            }
            String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8)
        }

    /**
     * The rows the record states, read only for what a read-back needs: the kind of the
     * document, the name and generation it claims, and per file its path, digest and size.
     */
    private fun parseRecord(id: StashGenerationId, text: String): ParsedRecord {
        val document = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: return ParsedRecord.Malformed("not a JSON object")
        if (document.text("kind") != RECORD_KIND) return ParsedRecord.Malformed("not a stash record")
        if (document.text("name") != id.name) return ParsedRecord.Malformed("it names another stash")
        if ((document["generation"] as? JsonPrimitive)?.intOrNull != id.generation) {
            return ParsedRecord.Malformed("it states another generation")
        }
        val entries = document["files"] as? JsonArray ?: return ParsedRecord.Malformed("it lists no files")
        val rows = ArrayList<Row>(entries.size)
        for (entry in entries) {
            val row = entry as? JsonObject ?: return ParsedRecord.Malformed("a file row is not an object")
            val relPath = row.text("relPath")?.takeIf { it.isNotEmpty() }
                ?: return ParsedRecord.Malformed("a file row names no path")
            val sha256 = row.text("sha256")?.takeIf(Sha256::isSha256Hex)
                ?: return ParsedRecord.Malformed("'$relPath' carries no canonical digest")
            val sizeBytes = (row["sizeBytes"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }
                ?: return ParsedRecord.Malformed("'$relPath' carries no size")
            rows.add(Row(relPath, sha256, sizeBytes))
        }
        if (rows.map { it.relPath }.toSet().size != rows.size) {
            return ParsedRecord.Malformed("a path is named twice")
        }
        return ParsedRecord.Rows(rows)
    }

    private fun JsonObject.text(field: String): String? =
        (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun unreadable(id: StashGenerationId, detail: String): StashGenerationResult =
        refused(StashGenerationRefusal.Unreadable(id, detail))

    private fun refused(refusal: StashGenerationRefusal): StashGenerationResult =
        StashGenerationResult.Refused(refusal)

    private class MissingGeneration : IOException()

    private class Row(val relPath: String, val sha256: String, val sizeBytes: Long)

    private sealed interface Located {
        data object Absent : Located
        class Refused(val detail: String) : Located
        class Found(val dir: Path) : Located
    }

    private sealed interface ParsedRecord {
        class Rows(val rows: List<Row>) : ParsedRecord
        class Malformed(val detail: String) : ParsedRecord
    }

    private sealed interface FileRead {
        class Verified(val content: StashFileContent) : FileRead
        class Refused(val refusal: StashGenerationRefusal) : FileRead
    }

    private companion object {
        // The layout the runtime's stash writes: `stashes/<runId>/<name>/gen-<N>/` holding the
        // record and the captured tree. It is read here and written only by the runtime.
        const val STASHES_DIR = "stashes"
        const val GENERATION_PREFIX = "gen-"
        const val RECORD_FILE_NAME = "MANIFEST.json"
        const val TREE_DIR = "snapshot"
        const val RECORD_KIND = "stash-manifest"
        const val PATH_SEPARATOR = "/"
        const val MAX_RECORD_BYTES = 16L * 1024 * 1024

        /**
         * True when the identity can name a generation directory: the run id is one the
         * durable plane can name, the name is a single path segment, and the generation is a
         * positive number.
         */
        fun namesALocation(id: StashGenerationId): Boolean =
            RunId.isNameable(id.runId) && isSingleSegment(id.runId) && isSingleSegment(id.name) &&
                id.generation >= 1

        fun isSingleSegment(name: String): Boolean =
            name.isNotBlank() && name != "." && name != ".." &&
                name.none { it == '/' || it == '\\' || it == '\u0000' }
    }
}
