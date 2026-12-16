package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolHandle
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Resolves a path relative to an installation root, or answers `null` when
 * the resolved path escapes that root.
 *
 * The containment check is lexical, over normalized absolute paths: a
 * relative entry that climbs out of its installation is refused outright,
 * and an absolute entry is accepted only when it already lives inside the
 * root it claims to belong to.
 */
internal fun containedPath(root: Path, relative: String): Path? {
    if (relative.isBlank()) return null
    val candidate = Path.of(relative)
    val resolved = (if (candidate.isAbsolute) candidate else root.resolve(candidate)).normalize()
    return if (resolved.startsWith(root)) resolved else null
}

/**
 * Reads tool releases already installed under one root and verifies them
 * against a requirement before handing anything over.
 *
 * An installation has one layout, stated here and nowhere else:
 *
 * ```text
 * <root>/<name>/<version>/tool.json
 * <root>/<name>/<version>/manifest.json   (when an installer produced one)
 * <root>/<name>/<version>/bin/…           (or the directories the descriptor names)
 * ```
 *
 * The descriptor is a JSON object with `name`, `version` and `digest`, plus
 * the optional `binDirs` (relative directories put on `PATH`, default
 * `["bin"]`) and `exports` (variables the tool publishes, each value a path
 * relative to its installation root; `"."` exports the root itself). When a
 * manifest is present, the tree is also re-digested and must reproduce the
 * digest the descriptor and the manifest both carry: a release whose bytes
 * changed after verification is refused instead of activated on trust.
 *
 * Acquiring verifies before it hands anything over: the installation must
 * exist at the requested name and version, the descriptor must agree with
 * the path it was found at, a digest the requirement pins must equal the
 * descriptor's, and every directory and export must resolve inside the
 * installation. A release that fails any of those is refused with the
 * reason named, and no handle is handed out. The reader installs nothing
 * and calls nothing remote, and closing a handle deletes nothing, because
 * an installation is shared by every scope that activates it.
 *
 * The reader answers for identity and content only. The platform a
 * manifest names is part of that content statement, but whether it matches
 * the machine is the catalogue provider's policy, checked where a
 * catalogue stands; a tree without a manifest carries no platform fact
 * for either reader to check, and is verified by its descriptor alone.
 *
 * With no configured root, every acquisition is refused as unconfigured: a
 * scope that needs a tool on a machine with no configured installations
 * fails by name rather than running without the tool it declared.
 *
 * Construction goes through [ToolingInstaller.create] in read-only mode,
 * the one public entry for this reader; the class itself stays internal
 * so no Kotlin consumer compiles against it directly.
 */
internal class InstalledToolReader(private val root: Path?) : ToolProvider {

    /**
     * Acquires [requirement] if a verified installation satisfies it.
     *
     * On [ToolAcquisition.Acquired] the caller owns the handle and must
     * close it when the scope that acquired it ends, on every path out of
     * that scope. On [ToolAcquisition.Refused] nothing was acquired and
     * nothing needs closing.
     */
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
        val manifestProblem = verifyManifest(installation, descriptor)
        if (manifestProblem != null) {
            return ToolAcquisition.Refused(ToolRefusal.InvalidDescriptor(requirement, manifestProblem))
        }
        val materialization = materialize(installation, descriptor)
            ?: return ToolAcquisition.Refused(
                ToolRefusal.InvalidDescriptor(
                    requirement,
                    "a directory or export of the installation escapes its root or does not exist",
                ),
            )
        return ToolAcquisition.Acquired(InstalledToolHandle(materialization))
    }

    /**
     * Why the installed tree does not reproduce its manifest, or `null` when it does.
     *
     * An installation without a manifest carries no content receipt beyond
     * its descriptor, and is verified by the descriptor alone, exactly as
     * installations placed by hand always were.
     */
    private fun verifyManifest(installation: Path, descriptor: Descriptor): String? {
        val file = installation.resolve(MANIFEST_NAME)
        if (!Files.isRegularFile(file)) return null
        val manifest = ToolManifests.read(file) ?: return "manifest.json is unreadable"
        if (manifest.name != descriptor.name || manifest.version != descriptor.version) {
            return "manifest.json names a different release than tool.json"
        }
        if (manifest.digest != descriptor.release.digest) {
            return "manifest.json digest does not match tool.json"
        }
        return when (val walk = ToolManifests.walk(installation, null)) {
            is TreeWalk.Walked ->
                if (ToolManifests.digestOf(walk.files) == manifest.digest) {
                    null
                } else {
                    "installed content does not match manifest.json"
                }
            is TreeWalk.EscapingLink -> "a symlink in the installation escapes its root: ${walk.path}"
            is TreeWalk.OverQuota -> walk.detail
            is TreeWalk.Failed -> "the installed tree could not be verified: ${walk.detail}"
        }
    }

    private fun readDescriptor(installation: Path): Descriptor? {
        val file = installation.resolve(TOOL_DESCRIPTOR_NAME)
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
            val resolved = containedPath(rootPath, relative) ?: return null
            if (!Files.isDirectory(resolved)) return null
            binDirectories.add(resolved.toString())
        }
        val exports = LinkedHashMap<String, String>()
        for ((variable, relative) in descriptor.exports) {
            val resolved = containedPath(rootPath, relative) ?: return null
            exports[variable] = resolved.toString()
        }
        return ToolMaterialization(
            release = descriptor.release,
            root = rootPath.toString(),
            binDirectories = binDirectories,
            exports = exports,
        )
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

    private class InstalledToolHandle(
        override val materialization: ToolMaterialization,
    ) : ToolHandle {
        override fun close() {
            // The installation is shared and read-only for the reader:
            // releasing a scope drops the reference and deletes nothing.
        }
    }
}
