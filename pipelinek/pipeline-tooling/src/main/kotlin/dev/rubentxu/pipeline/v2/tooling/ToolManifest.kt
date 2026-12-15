package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// The content manifest of an installed release: every file the tree holds,
// the digest of its bytes, and whether it is executable, so a later reader
// can answer whether the tree in front of it is the tree that was verified.
// The manifest and the activation descriptor are excluded from the walk by
// name: the digest is computed over the payload an installer produced, and
// the two files that describe that payload cannot describe themselves.

internal const val MANIFEST_NAME = "manifest.json"
internal const val TOOL_DESCRIPTOR_NAME = "tool.json"

internal data class ManifestFile(
    val path: String,
    val sha256: String,
    val executable: Boolean,
    val size: Long,
    val linkTarget: String?,
)

internal data class ToolManifest(
    val name: String,
    val version: String,
    val platform: String,
    val digest: Digest,
    val files: List<ManifestFile>,
)

internal sealed interface TreeWalk {
    data class Walked(val files: List<ManifestFile>) : TreeWalk
    data class EscapingLink(val path: String) : TreeWalk
    data class OverQuota(val detail: String) : TreeWalk
    data class Failed(val detail: String) : TreeWalk
}

internal object ToolManifests {

    private val EXCLUDED_AT_ROOT: Set<String> = setOf(MANIFEST_NAME, TOOL_DESCRIPTOR_NAME)
    private val prettyJson = Json { prettyPrint = true }

    /**
     * The content identity of [files]: a digest over the canonical lines
     * `path|hash-or-link-target|executable|size`, sorted by path.
     *
     * Symlinks contribute their target text instead of the bytes behind it,
     * because the target is what the tree states; the bytes belong to the
     * file the target names, which the walk lists in its own right when it
     * lives inside the tree.
     */
    fun digestOf(files: List<ManifestFile>): Digest {
        val canonical = files.sortedBy { it.path }.joinToString("\n") { file ->
            val content = file.linkTarget?.let { "link:$it" } ?: file.sha256
            "${file.path}|$content|${if (file.executable) "x" else "-"}|${file.size}"
        }
        return Digest("sha256:" + sha256Hex(canonical.toByteArray(Charsets.UTF_8)))
    }

    /**
     * Walks [root] into manifest files, applying [limits] when one is given.
     *
     * A null limit means verification of a tree an earlier installation
     * already accepted, where the question is identity and not quota. A
     * symlink whose target resolves outside [root] stops the walk: such a
     * tree names content on another machine and cannot be relocated by
     * moving the directory.
     */
    fun walk(root: Path, limits: ToolInstallLimits?): TreeWalk {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val files = mutableListOf<ManifestFile>()
        var totalBytes = 0L
        try {
            Files.walk(normalizedRoot).use { stream ->
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry == normalizedRoot) continue
                    val relative = normalizedRoot.relativize(entry.toAbsolutePath().normalize())
                    val path = relative.toString().replace('\\', '/')
                    if (path !in EXCLUDED_AT_ROOT) {
                        val outcome = describe(entry, normalizedRoot, path)
                        when (outcome) {
                            is DescribeOutcome.File -> {
                                files += outcome.file
                                totalBytes += outcome.file.size
                            }
                            is DescribeOutcome.Escaping -> return TreeWalk.EscapingLink(outcome.path)
                            DescribeOutcome.Directory -> Unit
                        }
                        if (limits != null && files.size > limits.maxInstalledFiles) {
                            return TreeWalk.OverQuota(
                                "installed tree exceeds the allowed ${limits.maxInstalledFiles} files",
                            )
                        }
                        if (limits != null && totalBytes > limits.maxInstalledBytes) {
                            return TreeWalk.OverQuota(
                                "installed tree exceeds the allowed ${limits.maxInstalledBytes} bytes",
                            )
                        }
                    }
                }
            }
        } catch (error: IOException) {
            return TreeWalk.Failed(error.message ?: "the installed tree could not be read")
        } catch (error: RuntimeException) {
            return TreeWalk.Failed(error.message ?: "the installed tree could not be read")
        }
        return TreeWalk.Walked(files.sortedBy { it.path })
    }

    /** Reads a manifest file, answering `null` for anything that is not one whole. */
    fun read(file: Path): ToolManifest? {
        val root = try {
            Json.parseToJsonElement(Files.readString(file)).jsonObject
        } catch (error: Exception) {
            return null
        }
        if (root.long("schema") != 1L) return null
        val name = root.text("name") ?: return null
        val version = root.text("version") ?: return null
        val platform = root.text("platform") ?: return null
        val digest = root.text("digest")?.takeIf(String::isNotBlank) ?: return null
        val elements = try {
            root["files"]?.jsonArray
        } catch (error: Exception) {
            return null
        } ?: return null
        val files = elements.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val path = entry.text("path") ?: return@mapNotNull null
            val size = entry.long("size") ?: return@mapNotNull null
            val linkTarget = entry.text("linkTarget")
            if (linkTarget == null) {
                val sha256 = entry.text("sha256") ?: return@mapNotNull null
                val executable = (entry["executable"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
                    ?: return@mapNotNull null
                ManifestFile(path, sha256, executable, size, null)
            } else {
                ManifestFile(path, "", false, size, linkTarget)
            }
        }
        if (files.size != elements.size) return null
        return try {
            ToolManifest(name, version, platform, Digest(digest), files)
        } catch (error: IllegalArgumentException) {
            null
        }
    }

    /** Writes [manifest] as the `manifest.json` of an installation root. */
    fun write(file: Path, manifest: ToolManifest) {
        val files = buildJsonArray {
            for (entry in manifest.files) {
                add(
                    buildJsonObject {
                        put("path", JsonPrimitive(entry.path))
                        if (entry.linkTarget != null) {
                            put("linkTarget", JsonPrimitive(entry.linkTarget))
                        } else {
                            put("sha256", JsonPrimitive(entry.sha256))
                            put("executable", JsonPrimitive(entry.executable))
                        }
                        put("size", JsonPrimitive(entry.size))
                    },
                )
            }
        }
        val root = buildJsonObject {
            put("schema", JsonPrimitive(1))
            put("name", JsonPrimitive(manifest.name))
            put("version", JsonPrimitive(manifest.version))
            put("platform", JsonPrimitive(manifest.platform))
            put("digest", JsonPrimitive(manifest.digest.value))
            put("files", files)
        }
        Files.writeString(file, prettyJson.encodeToString(JsonObject.serializer(), root) + "\n")
    }

    private sealed interface DescribeOutcome {
        data class File(val file: ManifestFile) : DescribeOutcome
        data class Escaping(val path: String) : DescribeOutcome
        data object Directory : DescribeOutcome
    }

    private fun describe(entry: Path, root: Path, path: String): DescribeOutcome {
        if (Files.isSymbolicLink(entry)) {
            val target = try {
                Files.readSymbolicLink(entry)
            } catch (error: IOException) {
                return DescribeOutcome.Escaping(path)
            }
            val resolved = (entry.parent.resolve(target)).normalize()
            if (!resolved.startsWith(root)) return DescribeOutcome.Escaping(path)
            val targetText = target.toString().replace('\\', '/')
            return DescribeOutcome.File(
                ManifestFile(path, "", false, targetText.toByteArray(Charsets.UTF_8).size.toLong(), targetText),
            )
        }
        if (Files.isDirectory(entry)) return DescribeOutcome.Directory
        val sha256 = sha256HexOfFile(entry)
        return DescribeOutcome.File(
            ManifestFile(path, sha256, Files.isExecutable(entry), Files.size(entry), null),
        )
    }

    private fun sha256HexOfFile(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { stream: InputStream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            builder.append(digits[value ushr 4])
            builder.append(digits[value and 0xF])
        }
        return builder.toString()
    }

    private fun JsonObject.text(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

    private fun JsonObject.long(key: String): Long? =
        this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}
