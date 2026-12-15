package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolHandle
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * The provider over tool releases already installed on this machine.
 *
 * An installation has one layout, stated here and nowhere else:
 *
 * ```text
 * <root>/<name>/<version>/tool.json
 * <root>/<name>/<version>/bin/…        (or the directories the descriptor names)
 * ```
 *
 * The descriptor is a JSON object with `name`, `version` and `digest`, plus
 * the optional `binDirs` (relative directories put on `PATH`, default
 * `["bin"]`) and `exports` (variables the tool publishes, each value a path
 * relative to its installation root; `"."` exports the root itself).
 *
 * Acquiring verifies before it hands anything over: the installation must
 * exist at the requested name and version, the descriptor must agree with
 * the path it was found at, a digest the requirement pins must equal the
 * descriptor's, and every directory and export must resolve inside the
 * installation. A release that fails any of those is refused with the
 * reason named, and no handle is handed out. The provider installs nothing
 * and calls nothing remote: an installation is a fact a human or another
 * tool put on this machine beforehand.
 *
 * Handles are closed references, not ownership: closing one ends the scope
 * that held it and deletes nothing, because the installation is shared by
 * every scope that activates it.
 *
 * The root is configured by the `pipelinek.tools.root` system property or
 * the `PIPELINEK_TOOLS_ROOT` environment variable. With neither, every
 * acquisition is refused as unconfigured: a scope that needs a tool on a
 * machine with no configured installations fails by name rather than
 * running without the tool it declared.
 */
class LocalToolProvider(private val root: Path?) : ToolProvider {

    override fun acquire(requirement: ToolRequirement): ToolAcquisition {
        val base = root ?: return ToolAcquisition.Refused(ToolRefusal.Unconfigured)
        val installation = base.resolve(requirement.name).resolve(requirement.version)
        if (!Files.isDirectory(installation)) {
            return ToolAcquisition.Refused(ToolRefusal.NotInstalled(requirement))
        }
        val descriptor = readDescriptor(installation)
            ?: return ToolAcquisition.Refused(
                ToolRefusal.InvalidDescriptor(requirement, "descriptor tool.json is missing or unreadable"),
            )
        if (descriptor.name != requirement.name) {
            return ToolAcquisition.Refused(
                ToolRefusal.InvalidDescriptor(
                    requirement,
                    "descriptor names tool '${descriptor.name}' but lives under '${requirement.name}'",
                ),
            )
        }
        if (descriptor.version != requirement.version) {
            return ToolAcquisition.Refused(ToolRefusal.VersionMismatch(requirement, descriptor.version))
        }
        val pinned = requirement.digest
        if (pinned != null && pinned != descriptor.release.digest) {
            return ToolAcquisition.Refused(
                ToolRefusal.DigestMismatch(requirement, pinned, descriptor.release.digest),
            )
        }
        val materialization = materialize(installation, descriptor)
            ?: return ToolAcquisition.Refused(
                ToolRefusal.InvalidDescriptor(
                    requirement,
                    "a directory or export of the installation escapes its root or does not exist",
                ),
            )
        return ToolAcquisition.Acquired(LocalToolHandle(materialization))
    }

    private fun readDescriptor(installation: Path): Descriptor? {
        val file = installation.resolve(DESCRIPTOR_NAME)
        if (!Files.isRegularFile(file)) return null
        val parsed = try {
            Json.parseToJsonElement(Files.readString(file)).jsonObject
        } catch (error: Exception) {
            return null
        }
        val name = parsed.text("name") ?: return null
        val version = parsed.text("version") ?: return null
        val digest = parsed.text("digest")?.takeIf(String::isNotBlank) ?: return null
        val binDirs = parsed["binDirs"]?.let { element ->
            try {
                element.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
            } catch (error: Exception) {
                return null
            }
        } ?: listOf("bin")
        val exportsElement = parsed["exports"]
        val exportsObject = when {
            exportsElement == null -> JsonObject(emptyMap())
            exportsElement is JsonObject -> exportsElement
            else -> return null
        }
        val exports = exportsObject.mapNotNull { (variable, value) ->
            value.jsonPrimitive.contentOrNull?.let { variable to it }
        }.toMap()
        if (exportsObject.size != exports.size) return null
        return try {
            Descriptor(
                name = name,
                version = version,
                release = ToolRelease(name, version, Digest(digest)),
                binDirs = binDirs,
                exports = exports,
            )
        } catch (invalid: IllegalArgumentException) {
            null
        }
    }

    private fun materialize(installation: Path, descriptor: Descriptor): ToolMaterialization? {
        val rootPath = installation.toAbsolutePath().normalize()
        val binDirectories = mutableListOf<String>()
        for (relative in descriptor.binDirs) {
            val resolved = contained(rootPath, relative) ?: return null
            if (!Files.isDirectory(resolved)) return null
            binDirectories.add(resolved.toString())
        }
        val exports = LinkedHashMap<String, String>()
        for ((variable, relative) in descriptor.exports) {
            val resolved = contained(rootPath, relative) ?: return null
            exports[variable] = resolved.toString()
        }
        return ToolMaterialization(
            release = descriptor.release,
            root = rootPath.toString(),
            binDirectories = binDirectories,
            exports = exports,
        )
    }

    private fun contained(rootPath: Path, relative: String): Path? {
        if (relative.isBlank()) return null
        val candidate = Path.of(relative)
        val resolved = (if (candidate.isAbsolute) candidate else rootPath.resolve(candidate)).normalize()
        return if (resolved.startsWith(rootPath)) resolved else null
    }

    private fun JsonObject.text(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

    private data class Descriptor(
        val name: String,
        val version: String,
        val release: ToolRelease,
        val binDirs: List<String>,
        val exports: Map<String, String>,
    )

    private class LocalToolHandle(
        override val materialization: ToolMaterialization,
    ) : ToolHandle {
        override fun close() {
            // The installation is shared and read-only for the provider:
            // releasing a scope drops the reference and deletes nothing.
        }
    }

    companion object {
        private const val DESCRIPTOR_NAME = "tool.json"
        private const val ROOT_PROPERTY = "pipelinek.tools.root"
        private const val ROOT_ENVIRONMENT = "PIPELINEK_TOOLS_ROOT"

        /** The provider over the installations this machine configuration names, if any. */
        fun fromEnvironment(): LocalToolProvider {
            val configured = System.getProperty(ROOT_PROPERTY)
                ?.takeIf(String::isNotBlank)
                ?: System.getenv(ROOT_ENVIRONMENT)?.takeIf(String::isNotBlank)
            return LocalToolProvider(configured?.let(Path::of))
        }
    }
}
