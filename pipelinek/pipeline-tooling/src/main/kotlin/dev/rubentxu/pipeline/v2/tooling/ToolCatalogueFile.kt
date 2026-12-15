package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import dev.rubentxu.pipeline.v2.domain.tool.ToolLock
import dev.rubentxu.pipeline.v2.domain.tool.ToolLockEntry
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolRecipe
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
// written atomically, so a reader never observes half a receipt.

internal sealed interface CatalogueLoad {
    data class Loaded(val catalogue: ToolCatalogue, val limits: ToolInstallLimits) : CatalogueLoad
    data class Failed(val detail: String) : CatalogueLoad
}

internal sealed interface LockLoad {
    data class Loaded(val lock: ToolLock) : LockLoad
    data class Failed(val detail: String) : LockLoad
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
