package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import dev.rubentxu.pipeline.v2.domain.tool.ToolLock
import dev.rubentxu.pipeline.v2.domain.tool.ToolLockEntry
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolRecipe
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// The file forms of the catalogue and the lock. Both files are operator
// material read element by element into the domain types, whose own guards
// reject what the catalogue promises: a malformed file answers as a failed
// load naming the field, never as a catalogue nobody approved. The lock is
// written atomically, so a reader never observes half a receipt. Recording
// an entry goes further: the current lock is reread and merged under a
// brief inter-process exclusion, because two installations that each
// rewrite the whole file from the picture they loaded earlier would lose
// whichever entry the other recorded in between.

internal sealed interface CatalogueLoad {
    data class Loaded(val catalogue: ToolCatalogue, val limits: ToolInstallLimits) : CatalogueLoad
    data class Failed(val detail: String) : CatalogueLoad
}

internal sealed interface LockLoad {
    data class Loaded(val lock: ToolLock) : LockLoad
    data class Failed(val detail: String) : LockLoad
}

/** What recording one entry under exclusion found in the current lock. */
internal sealed interface LockMerge {

    /** The entry was absent and is now recorded beside every entry that stood. */
    data class Written(val lock: ToolLock) : LockMerge

    /** The same entry already stood under its key; recording it again changes nothing. */
    data object AlreadyPresent : LockMerge

    /** A different entry already stands under the key; it was kept, not replaced. */
    data class Conflict(val existing: ToolLockEntry) : LockMerge

    /** The lock could not be locked, read or written; the previous lock stands whole. */
    data class Failed(val detail: String) : LockMerge
}

internal object ToolCatalogueFile {

    private val prettyJson = Json { prettyPrint = true }

    /** Loads the catalogue at [path], answering the named reason when it cannot be read as written. */
    fun loadCatalogue(path: Path): CatalogueLoad {
        val root = readJsonObject(path) ?: return CatalogueLoad.Failed("catalogue '$path' is not a JSON object")
        return try {
            CatalogueLoad.Loaded(
                catalogue = ToolCatalogue(
                    schema = root.int("schema") ?: 1,
                    recipes = (root.array("recipes") ?: JsonArray(emptyList())).map { element ->
                        recipe(element as? JsonObject ?: catalogueFail("recipes entry is not an object"))
                    },
                    allowedBackends = root.stringList("allowedBackends"),
                    allowedSources = root.stringList("allowedSources"),
                    offline = root.bool("offline") ?: false,
                ),
                limits = limits(root.obj("limits")),
            )
        } catch (error: CatalogueProblem) {
            CatalogueLoad.Failed(error.detail)
        } catch (error: IllegalArgumentException) {
            CatalogueLoad.Failed(error.message ?: "catalogue is invalid")
        }
    }

    /**
     * Loads the lock at [path].
     *
     * A missing path or a missing file answers an empty lock: nothing has
     * been verified yet on this machine, which is a fact and not an error.
     * A file that is present and unreadable is an error, because treating
     * it as empty would silently unpin every receipt it carried.
     */
    fun loadLock(path: Path?): LockLoad {
        if (path == null || !Files.isRegularFile(path)) return LockLoad.Loaded(ToolLock())
        val root = readJsonObject(path) ?: return LockLoad.Failed("lock '$path' is not a JSON object")
        return try {
            LockLoad.Loaded(
                ToolLock(
                    schema = root.int("schema") ?: 1,
                    entries = (root.array("entries") ?: JsonArray(emptyList())).map { element ->
                        lockEntry(element as? JsonObject ?: catalogueFail("entries entry is not an object"))
                    },
                ),
            )
        } catch (error: CatalogueProblem) {
            LockLoad.Failed(error.detail)
        } catch (error: IllegalArgumentException) {
            LockLoad.Failed(error.message ?: "lock is invalid")
        }
    }

    /**
     * Writes [lock] to [path] atomically: a temporary sibling is moved over
     * the destination, so a crash mid-write leaves the previous lock whole.
     *
     * @throws IOException when the lock cannot be written; the caller refuses
     *   the acquisition rather than installing without a receipt.
     */
    fun writeLock(path: Path, lock: ToolLock) {
        val entries = buildJsonArray {
            for (entry in lock.entries) {
                add(
                    buildJsonObject {
                        put("name", JsonPrimitive(entry.name))
                        put("version", JsonPrimitive(entry.version))
                        put("platform", JsonPrimitive(entry.platform.value))
                        put("backend", JsonPrimitive(entry.backend))
                        put("toolSpec", JsonPrimitive(entry.toolSpec))
                        put("source", JsonPrimitive(entry.source))
                        put("digest", JsonPrimitive(entry.digest.value))
                    },
                )
            }
        }
        val root = buildJsonObject {
            put("schema", JsonPrimitive(lock.schema))
            put("entries", entries)
        }
        val parent = path.toAbsolutePath().parent
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, "tool-lock", ".tmp")
        try {
            Files.writeString(temporary, prettyJson.encodeToString(JsonObject.serializer(), root) + "\n")
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /**
     * Records [entry] in the lock at [path] against the lock as it stands now.
     *
     * The reread, the comparison and the write happen under one brief
     * exclusion between processes — an exclusive lock on the sibling file
     * `<lock>.lock`, taken with retries for a bounded time — so an entry
     * another writer recorded while this one was installing or reading is
     * still there to be kept. Independent keys merge: the answer carries
     * every previous entry plus the new one. The same key with a different
     * entry is a [LockMerge.Conflict] and replaces nothing, because two
     * receipts for one key cannot both be the verified truth and choosing
     * silently would rewrite the one that stood. The identical entry is
     * [LockMerge.AlreadyPresent], so a repeated recording is idempotent.
     *
     * The exclusion never covers an installation, only this reread and
     * write. A lock that cannot be locked, read or written answers
     * [LockMerge.Failed] and the previous lock stands whole, because the
     * write itself is the atomic one above.
     */
    fun mergeLockEntry(path: Path, entry: ToolLockEntry): LockMerge {
        val parent = path.toAbsolutePath().parent
        val sidecar = parent.resolve(path.fileName.toString() + ".lock")
        val channel = try {
            Files.createDirectories(parent)
            FileChannel.open(sidecar, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } catch (error: IOException) {
            return LockMerge.Failed(error.message ?: "the tool lock could not be opened for exclusion")
        }
        return channel.use { opened ->
            val lock = acquireExclusion(opened)
                ?: return LockMerge.Failed("the tool lock could not be excluded within the allowed time")
            try {
                mergeUnderExclusion(path, entry)
            } finally {
                lock.release()
            }
        }
    }

    private fun mergeUnderExclusion(path: Path, entry: ToolLockEntry): LockMerge {
        val current = when (val loaded = loadLock(path)) {
            is LockLoad.Loaded -> loaded.lock
            is LockLoad.Failed -> return LockMerge.Failed(loaded.detail)
        }
        val existing = current.find(entry.name, entry.version, entry.platform)
        if (existing == entry) return LockMerge.AlreadyPresent
        if (existing != null) return LockMerge.Conflict(existing)
        val merged = current.withEntry(entry)
        return try {
            writeLock(path, merged)
            LockMerge.Written(merged)
        } catch (error: IOException) {
            LockMerge.Failed(error.message ?: "the tool lock could not be written")
        }
    }

    // A held exclusion answers by refusing tryLock, and a second channel of
    // this same process answers with OverlappingFileLockException: both are
    // "held by someone else", so both retry until the bounded wait expires.
    private fun acquireExclusion(channel: FileChannel): java.nio.channels.FileLock? {
        val deadline = System.nanoTime() + LOCK_EXCLUSION_TIMEOUT_NANOS
        while (true) {
            try {
                channel.tryLock()?.let { return it }
            } catch (error: OverlappingFileLockException) {
                // Held through another channel of this process; retry as below.
            } catch (error: IOException) {
                return null
            }
            if (System.nanoTime() >= deadline) return null
            try {
                Thread.sleep(LOCK_EXCLUSION_RETRY_MILLIS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    private const val LOCK_EXCLUSION_TIMEOUT_NANOS: Long = 10_000_000_000L
    private const val LOCK_EXCLUSION_RETRY_MILLIS: Long = 10L

    private fun recipe(entry: JsonObject): ToolRecipe = ToolRecipe(
        name = entry.requiredText("name"),
        version = entry.requiredText("version"),
        platform = ToolPlatform(entry.requiredText("platform")),
        backend = entry.requiredText("backend"),
        toolSpec = entry.requiredText("toolSpec"),
        source = entry.requiredText("source"),
        binDirs = entry.stringListOrNull("binDirs") ?: listOf("bin"),
        exports = entry.stringMap("exports"),
        executables = entry.stringList("executables"),
    )

    private fun lockEntry(entry: JsonObject): ToolLockEntry = ToolLockEntry(
        name = entry.requiredText("name"),
        version = entry.requiredText("version"),
        platform = ToolPlatform(entry.requiredText("platform")),
        backend = entry.requiredText("backend"),
        toolSpec = entry.requiredText("toolSpec"),
        source = entry.requiredText("source"),
        digest = Digest(entry.requiredText("digest")),
    )

    private fun limits(entry: JsonObject?): ToolInstallLimits {
        if (entry == null) return ToolInstallLimits()
        return ToolInstallLimits(
            timeoutSeconds = entry.long("timeoutSeconds") ?: ToolInstallLimits.DEFAULT_TIMEOUT_SECONDS,
            maxOutputBytes = entry.long("maxOutputBytes") ?: ToolInstallLimits.DEFAULT_MAX_OUTPUT_BYTES,
            maxInstalledBytes = entry.long("maxInstalledBytes") ?: ToolInstallLimits.DEFAULT_MAX_INSTALLED_BYTES,
            maxInstalledFiles = entry.int("maxInstalledFiles") ?: ToolInstallLimits.DEFAULT_MAX_INSTALLED_FILES,
        )
    }

    private fun readJsonObject(path: Path): JsonObject? {
        if (!Files.isRegularFile(path)) return null
        return try {
            Json.parseToJsonElement(Files.readString(path)).jsonObject
        } catch (error: Exception) {
            null
        }
    }
}

private class CatalogueProblem(val detail: String) : Exception(detail)

private fun catalogueFail(detail: String): Nothing = throw CatalogueProblem(detail)

private fun JsonObject.obj(key: String): JsonObject? = this[key]?.let { element ->
    element as? JsonObject ?: catalogueFail("'$key' must be an object")
}

private fun JsonObject.array(key: String): JsonArray? = this[key]?.let { element ->
    try {
        element.jsonArray
    } catch (error: Exception) {
        catalogueFail("'$key' must be an array")
    }
}

private fun JsonObject.stringList(key: String): List<String> = stringListOrNull(key).orEmpty()

private fun JsonObject.stringListOrNull(key: String): List<String>? {
    val elements = array(key) ?: return null
    return elements.map { element ->
        element.jsonPrimitive.contentOrNull ?: catalogueFail("'$key' entries must be strings")
    }
}

private fun JsonObject.stringMap(key: String): Map<String, String> {
    val entry = obj(key) ?: return emptyMap()
    return entry.mapNotNull { (variable, value) ->
        value.jsonPrimitive.contentOrNull?.let { variable to it }
    }.toMap().also { parsed ->
        if (parsed.size != entry.size) catalogueFail("'$key' values must be strings")
    }
}

private fun JsonObject.requiredText(key: String): String =
    text(key) ?: catalogueFail("'$key' must be a non-blank string")

private fun JsonObject.text(key: String): String? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: catalogueFail("'$key' must be a string")
    return primitive.contentOrNull?.takeIf(String::isNotBlank)
}

private fun JsonObject.long(key: String): Long? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: catalogueFail("'$key' must be a number")
    return primitive.contentOrNull?.toLongOrNull() ?: catalogueFail("'$key' must be a number")
}

private fun JsonObject.int(key: String): Int? {
    val value = long(key) ?: return null
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) catalogueFail("'$key' is out of range")
    return value.toInt()
}

private fun JsonObject.bool(key: String): Boolean? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: catalogueFail("'$key' must be a boolean")
    return primitive.contentOrNull?.toBooleanStrictOrNull() ?: catalogueFail("'$key' must be a boolean")
}
