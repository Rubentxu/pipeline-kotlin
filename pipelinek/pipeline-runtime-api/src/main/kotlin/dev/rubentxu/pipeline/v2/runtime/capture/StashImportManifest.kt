package dev.rubentxu.pipeline.v2.runtime.capture

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The id under which a build advertises the import of a stash into a new run.
 *
 * A consumer asks the build's capability catalogue for this id before it hands a run a
 * stash import directory — `run --stash-import <dir>` on the command line, the `stashes`
 * field of `run.start` on the local service. A build that does not list it does not know the
 * option, and a consumer that sends it anyway is refused or, worse, ignored.
 */
const val STASH_IMPORT_CAPABILITY_ID: String = "stash.import.v1"

/**
 * The published description of one stash handed to a run before its first stage.
 *
 * An import directory holds this document as [MANIFEST_FILE_NAME] and the bytes of every
 * file it names under [FILES_DIR], at the file's [StashImportEntry.relPath]. A run started
 * with the directory verifies every file against the size and the digest the document
 * states and places them in its own stash store as the first generation of [name], so the
 * run's `unstash(name)` restores them exactly as it restores a stash the run took itself.
 *
 * This type is the FORMAT and nothing else: it checks the shape of the document — a name,
 * and per file a path, a canonical digest and a non-negative size — and it does not decide
 * whether a path stays confined, whether two files collide or whether a file may be
 * executable. Those decisions belong to the runtime that imports the directory, and it is
 * the only place that takes them.
 *
 * @property name the stash name the run's `unstash` restores the files under
 * @property files the files of the stash, in the order they are placed
 */
class StashImportManifest(val name: String, val files: List<StashImportEntry>) {

    init {
        require(name.isNotBlank()) { "a stash import names the stash it carries" }
    }

    /** The document as it is stored in an import directory. */
    fun toJson(): String {
        val document = buildJsonObject {
            put("format", JsonPrimitive(FORMAT))
            put("name", JsonPrimitive(name))
            put(
                "files",
                buildJsonArray {
                    for (file in files) {
                        add(
                            buildJsonObject {
                                put("relPath", JsonPrimitive(file.relPath))
                                put("sha256", JsonPrimitive(file.sha256))
                                put("sizeBytes", JsonPrimitive(file.sizeBytes))
                                put("executable", JsonPrimitive(file.executable))
                            },
                        )
                    }
                },
            )
        }
        return Json.encodeToString(JsonObject.serializer(), document)
    }

    /** The format, the file names of an import directory, and the ways to read and write one. */
    companion object {
        /** The version of the document. A document that states another one is refused. */
        const val FORMAT: String = "pipelinek.stash-import.v1"

        /** The name of the document inside an import directory. */
        const val MANIFEST_FILE_NAME: String = "stash-import.json"

        /** The directory, inside an import directory, that holds the bytes of the files. */
        const val FILES_DIR: String = "files"

        /**
         * Parses a document.
         *
         * Throws [IllegalArgumentException] when the text is not a document of [FORMAT]: not
         * JSON, another format, no name, or a file row without a path, a canonical digest or a
         * non-negative size. The `executable` field is optional and reads as `false`.
         */
        fun fromJson(text: String): StashImportManifest {
            val document = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (e: SerializationException) {
                null
            } ?: throw IllegalArgumentException("a stash import document is a JSON object")
            require(document.text("format") == FORMAT) {
                "a stash import document states the format '$FORMAT', not '${document.text("format")}'"
            }
            val name = requireNotNull(document.text("name")) { "a stash import document names its stash" }
            val rows = requireNotNull(document["files"] as? JsonArray) { "a stash import document lists its files" }
            val files = rows.map { element ->
                val row = requireNotNull(element as? JsonObject) { "a file row of a stash import is an object" }
                val relPath = requireNotNull(row.text("relPath")) { "a file row of a stash import names its path" }
                val sha256 = requireNotNull(row.text("sha256")?.takeIf(Sha256::isSha256Hex)) {
                    "the file row '$relPath' carries no canonical sha256 digest"
                }
                val sizeBytes = requireNotNull((row["sizeBytes"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }) {
                    "the file row '$relPath' carries no non-negative size"
                }
                val executable = row["executable"]?.let { flag ->
                    requireNotNull((flag as? JsonPrimitive)?.booleanOrNull) {
                        "the file row '$relPath' states 'executable' as something other than a boolean"
                    }
                } ?: false
                StashImportEntry(relPath, sha256, sizeBytes, executable)
            }
            return StashImportManifest(name, files)
        }

        /**
         * Reads the document of the import directory [directory].
         *
         * Throws [java.io.IOException] when the document cannot be read, and
         * [IllegalArgumentException] when it is not a document of [FORMAT] or is a symbolic
         * link rather than a file.
         */
        fun readFrom(directory: Path): StashImportManifest {
            val document = directory.resolve(MANIFEST_FILE_NAME)
            require(!Files.isSymbolicLink(document)) { "the stash import document is a symbolic link" }
            return fromJson(Files.readString(document))
        }

        /**
         * Writes [files] as the import directory of the stash [name] into [directory].
         *
         * The bytes go under [FILES_DIR] at each file's path, with the owner's execute
         * permission when the file carries it, and the document is written last, so a
         * directory that holds a document holds every file it names. [directory] is created
         * when absent and must be empty when present.
         *
         * Throws [IllegalArgumentException] when [directory] is not empty or when a path is
         * not a relative path that stays inside [FILES_DIR]; [java.io.IOException] when a
         * write fails. It does not verify the bytes against anything: the importing run does.
         */
        fun write(directory: Path, name: String, files: List<StashFileContent>): StashImportManifest {
            Files.createDirectories(directory)
            Files.list(directory).use { entries ->
                require(entries.findAny().isEmpty) { "the stash import directory '$directory' is not empty" }
            }
            val filesRoot = directory.resolve(FILES_DIR).toAbsolutePath().normalize()
            for (file in files) {
                val target = filesRoot.resolve(file.relPath).normalize()
                require(!Path.of(file.relPath).isAbsolute && target.startsWith(filesRoot) && target != filesRoot) {
                    "the stash file path '${file.relPath}' does not stay inside the import directory"
                }
                Files.createDirectories(target.parent)
                Files.write(target, file.bytes)
                // The permission travels in the document too; the bit on the file only keeps
                // the directory faithful for a reader that looks at it with other tools.
                if (file.executable) {
                    try {
                        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"))
                    } catch (e: UnsupportedOperationException) {
                        Unit
                    }
                }
            }
            val manifest = StashImportManifest(
                name = name,
                files = files.map { StashImportEntry(it.relPath, it.sha256, it.sizeBytes, it.executable) },
            )
            Files.writeString(directory.resolve(MANIFEST_FILE_NAME), manifest.toJson())
            return manifest
        }

        private fun JsonObject.text(field: String): String? =
            (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}

/**
 * One file of a stash import: where it goes, and the size and digest its bytes must have.
 *
 * @property relPath the path of the file relative to the directory `unstash` restores into,
 *   with `/` as the separator
 * @property sha256 the lowercase hex SHA-256 digest the bytes must have
 * @property sizeBytes the number of bytes the file must have
 * @property executable whether the file is placed with execute permission; a file that does
 *   not say so is placed without it, whatever permission its bytes carried in the directory
 */
data class StashImportEntry(
    val relPath: String,
    val sha256: String,
    val sizeBytes: Long,
    val executable: Boolean = false,
)
