package dev.rubentxu.pipeline.v2.domain.tool

import dev.rubentxu.pipeline.v2.domain.Digest
import kotlinx.serialization.Serializable

/**
 * The platform a tool release is built for: an operating system and a machine
 * architecture joined by a dash, such as `linux-x64` or `macos-arm64`.
 *
 * The value is a token, not a parsed pair: the only reader is an equality
 * check against the platform of the machine that runs the acquisition, so
 * the shape that matters is that it holds one word with no separator of its
 * own beyond the dash. A value with whitespace or a path separator inside
 * it could never be the current platform, and accepting it would only turn
 * a configuration mistake into a release that silently never matches.
 */
@JvmInline
@Serializable
value class ToolPlatform(val value: String) {
    init {
        require(value.isNotBlank() && !value.any { it.isWhitespace() || it == '/' || it == '\\' }) {
            "ToolPlatform.value must be one non-blank token without separators, was '$value'"
        }
    }

    override fun toString(): String = value

    /** The answers [current] derives from the runtime properties. */
    companion object {
        /**
         * The platform of the machine this process runs on.
         *
         * The operating system and the architecture are read from the system
         * properties the runtime guarantees and normalized to the tokens the
         * recipes are written with: `amd64` and `x86_64` both answer `x64`,
         * `aarch64` answers `arm64`, and a name nobody recognizes is kept
         * lowercased, so it matches no recipe instead of matching the wrong
         * one. The answer is derived, never configured: a caller that needs
         * a different platform supplies it explicitly instead of forging
         * this one.
         */
        fun current(): ToolPlatform {
            val os = System.getProperty("os.name").orEmpty()
            val arch = System.getProperty("os.arch").orEmpty()
            return ToolPlatform("${osToken(os)}-${archToken(arch)}")
        }

        private fun osToken(osName: String): String {
            val lowered = osName.lowercase()
            return when {
                lowered.startsWith("linux") -> "linux"
                lowered.startsWith("mac os") -> "macos"
                lowered.startsWith("windows") -> "windows"
                else -> lowered.replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "unknown" }
            }
        }

        private fun archToken(arch: String): String = when (arch.lowercase()) {
            "amd64", "x86_64", "x86-64" -> "x64"
            "aarch64", "arm64" -> "arm64"
            else -> arch.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "unknown" }
        }
    }
}

/**
 * The exact instruction for obtaining one tool release: which installer
 * backend, which tool specification and which source the release must come
 * from, and how the installed tree is activated.
 *
 * A recipe fixes more than a name and a version. It pins the backend that
 * produces the release, the full tool specification in the exact form
 * `<backend>:<name>@<version>`, and the precise source the content must be
 * obtained from, so an installation can be checked against an approved
 * origin instead of against whatever a registry answers today. The
 * specification carries the same name and version the recipe is keyed by,
 * and a fuzzy version such as `latest` is refused while the recipe is
 * built: a recipe is a pin, and a pin that moves is not a pin.
 *
 * Three identities stay separate in a recipe. The logical key is the name
 * and version a pipeline asks for. The platform is the machine shape the
 * release is built for. The content identity is not stated here at all: it
 * is produced by an installation and recorded in the lock, because the
 * digest of a tree nobody has installed yet is a claim nobody verified.
 *
 * The activation fields (`binDirs`, `exports`, `executables`) are relative
 * to the installation root the installer produces. They are a template the
 * installer output must satisfy, not a dereference of it: a value that is
 * absolute would tie the release to the machine that built the recipe, and
 * a recipe that did that would produce materializations no other machine
 * can activate.
 */
@Serializable
data class ToolRecipe(
    val name: String,
    val version: String,
    val platform: ToolPlatform,
    val backend: String,
    val toolSpec: String,
    val source: String,
    val binDirs: List<String> = listOf("bin"),
    val exports: Map<String, String> = emptyMap(),
    val executables: List<String> = emptyList(),
) {
    init {
        // Building the requirement reuses its guards: the logical key of a
        // recipe is a requirement without a pinned digest, because the
        // digest is produced by the installation and recorded in the lock.
        ToolRequirement(name, version)
        requireBackend(backend)
        requireExactSpec()
        require(source.isNotBlank() && source.none(Char::isWhitespace)) {
            "ToolRecipe.source must be one non-blank locator without whitespace, was '$source'"
        }
        requireRelative(binDirs, "binDirs")
        require(exports.keys.none(String::isBlank) && exports.values.none(String::isBlank)) {
            "ToolRecipe.exports must not carry a blank variable name or value"
        }
        requireRelative(exports.values.toList(), "exports")
        requireRelative(executables, "executables")
    }

    /** The logical key this recipe answers for, without a content pin. */
    val key: ToolRequirement get() = ToolRequirement(name, version)

    private fun requireExactSpec() {
        val colon = toolSpec.indexOf(':')
        val at = toolSpec.lastIndexOf('@')
        require(colon > 0 && at > colon + 1 && at < toolSpec.length - 1) {
            "ToolRecipe.toolSpec must have the exact form <backend>:<name>@<version>, was '$toolSpec'"
        }
        require(toolSpec.substring(0, colon) == backend) {
            "ToolRecipe.toolSpec names a backend other than '${backend}', was '$toolSpec'"
        }
        require(toolSpec.substring(colon + 1, at) == name) {
            "ToolRecipe.toolSpec names a tool other than '$name', was '$toolSpec'"
        }
        val specVersion = toolSpec.substring(at + 1)
        require(specVersion == version) {
            "ToolRecipe.toolSpec pins version '$specVersion' but the recipe is keyed by '$version'"
        }
        require(specVersion !in FUZZY_VERSIONS) {
            "ToolRecipe.toolSpec version '$specVersion' is not an exact pin"
        }
    }

    private fun requireRelative(values: List<String>, field: String) {
        require(values.none(String::isBlank)) { "ToolRecipe.$field must not carry a blank entry" }
        require(values.none { it.startsWith("/") || it.contains('\\') }) {
            "ToolRecipe.$field entries must be relative paths with forward separators"
        }
    }

    private fun requireBackend(value: String) {
        require(value.isNotBlank() && value.none { it.isWhitespace() || it == ':' || it == '@' || it == '/' }) {
            "ToolRecipe.backend must be one non-blank token, was '$value'"
        }
    }

    private companion object {
        val FUZZY_VERSIONS: Set<String> = setOf("latest", "lts", "stable", "current", "nightly", "canary")
    }
}

/**
 * What an installer may produce and spend while it obtains one release: how
 * long it may run, how much output it may emit, and how large the tree it
 * installs may grow.
 *
 * The bounds are part of the catalogue an operator approves, not of the
 * recipe: a recipe states what must be installed, and the limits state what
 * obtaining it may cost. Every bound is positive because a zero bound is
 * not a tight quota but a refusal that reads as a success limit nobody
 * chose. A caller that needs no bound still states one, so the answer to
 * "how much may this installation spend" always has a written reply.
 */
@Serializable
data class ToolInstallLimits(
    val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    val maxOutputBytes: Long = DEFAULT_MAX_OUTPUT_BYTES,
    val maxInstalledBytes: Long = DEFAULT_MAX_INSTALLED_BYTES,
    val maxInstalledFiles: Int = DEFAULT_MAX_INSTALLED_FILES,
) {
    init {
        require(timeoutSeconds > 0) { "ToolInstallLimits.timeoutSeconds must be positive" }
        require(maxOutputBytes > 0) { "ToolInstallLimits.maxOutputBytes must be positive" }
        require(maxInstalledBytes > 0) { "ToolInstallLimits.maxInstalledBytes must be positive" }
        require(maxInstalledFiles > 0) { "ToolInstallLimits.maxInstalledFiles must be positive" }
    }

    /** The bounds a catalogue that states none installs with. */
    companion object {
        const val DEFAULT_TIMEOUT_SECONDS: Long = 300L
        const val DEFAULT_MAX_OUTPUT_BYTES: Long = 1_048_576L
        const val DEFAULT_MAX_INSTALLED_BYTES: Long = 536_870_912L
        const val DEFAULT_MAX_INSTALLED_FILES: Int = 100_000
    }
}

/**
 * The set of recipes an operator has approved for installation on a
 * machine, together with the backends and sources those recipes may use.
 *
 * The catalogue is the approval, stated as data before any installer runs:
 * a recipe that is not in the catalogue cannot be installed, a backend
 * that is not allowed cannot produce a release even for a catalogued
 * recipe, and a source that is not approved cannot supply one. Approval of
 * a source is exact, or a prefix that ends at a path boundary: `https://`
 * followed by a host and a slash approves what lives under that prefix and
 * nothing beside it. An empty approval list approves nothing, because a
 * catalogue that forgot its sources must fail closed rather than install
 * from the first origin a registry proposes.
 *
 * Two recipes for the same logical key and platform cannot stand together:
 * the catalogue would approve two different receipts for one request, and
 * the installation would have to choose between approvals instead of
 * obeying one. Recipes for the same key on different platforms coexist,
 * because each machine installs only the release built for it.
 */
@Serializable
data class ToolCatalogue(
    val schema: Int = 1,
    val recipes: List<ToolRecipe> = emptyList(),
    val allowedBackends: List<String> = emptyList(),
    val allowedSources: List<String> = emptyList(),
    val offline: Boolean = false,
) {
    init {
        require(schema == 1) { "ToolCatalogue.schema must be 1, was $schema" }
        val keys = recipes.map { Triple(it.name, it.version, it.platform) }
        require(keys.size == keys.toSet().size) {
            "ToolCatalogue carries two recipes for the same name, version and platform"
        }
        require(allowedBackends.none(String::isBlank)) {
            "ToolCatalogue.allowedBackends must not carry a blank entry"
        }
        require(allowedSources.none { it.isBlank() || it.any(Char::isWhitespace) }) {
            "ToolCatalogue.allowedSources must not carry a blank entry or whitespace"
        }
    }

    /** The recipe for one logical key on one platform, or `null` when none is catalogued. */
    fun recipeFor(name: String, version: String, platform: ToolPlatform): ToolRecipe? =
        recipes.firstOrNull { it.name == name && it.version == version && it.platform == platform }

    /**
     * The platforms a logical key is catalogued for, in catalogue order.
     *
     * The answer lets a refusal name the platform the release exists for
     * when the current machine is not one of them, instead of reporting the
     * tool as absent on a machine where it was never offered.
     */
    fun platformsFor(name: String, version: String): List<ToolPlatform> =
        recipes.filter { it.name == name && it.version == version }.map { it.platform }

    /** Whether [source] is an approved origin under the catalogue policy. */
    fun sourceApproved(source: String): Boolean = allowedSources.any { approved ->
        source == approved || (approved.endsWith("/") && source.startsWith(approved))
    }
}

/**
 * One installation as it was produced and verified: the recipe it came
 * from, the exact source it was obtained from, and the digest of the tree
 * it installed.
 *
 * The entry is written after an installation has been verified, and it is
 * the record a later installation is checked against: the same logical key
 * on the same platform must be produced again with the same specification,
 * the same source and the same content digest, or the new content is
 * refused instead of quietly replacing what was verified. Changing what a
 * key resolves to is therefore an operator act on the lock, never a side
 * effect of a recipe edit.
 */
@Serializable
data class ToolLockEntry(
    val name: String,
    val version: String,
    val platform: ToolPlatform,
    val backend: String,
    val toolSpec: String,
    val source: String,
    val digest: Digest,
) {
    init {
        ToolRequirement(name, version)
        require(backend.isNotBlank()) { "ToolLockEntry.backend must not be blank" }
        require(toolSpec.isNotBlank()) { "ToolLockEntry.toolSpec must not be blank" }
        require(source.isNotBlank() && source.none(Char::isWhitespace)) {
            "ToolLockEntry.source must be one non-blank locator without whitespace"
        }
    }
}

/**
 * The lock of verified installations: one entry per logical key and
 * platform a machine has obtained and checked.
 *
 * The lock is what offline mode reads. It names, for each release already
 * present, the exact specification and source that produced it and the
 * digest its tree carried when it was verified, so an offline acquisition
 * can answer from content that is present and approved, or refuse by name
 * instead of reaching for a network nobody authorized.
 */
@Serializable
data class ToolLock(
    val schema: Int = 1,
    val entries: List<ToolLockEntry> = emptyList(),
) {
    init {
        require(schema == 1) { "ToolLock.schema must be 1, was $schema" }
        val keys = entries.map { Triple(it.name, it.version, it.platform) }
        require(keys.size == keys.toSet().size) {
            "ToolLock carries two entries for the same name, version and platform"
        }
    }

    /** The entry for one logical key on one platform, or `null` when nothing is locked there. */
    fun find(name: String, version: String, platform: ToolPlatform): ToolLockEntry? =
        entries.firstOrNull { it.name == name && it.version == version && it.platform == platform }

    /**
     * This lock with [entry] recorded under its key and platform.
     *
     * An entry for the same key and platform is replaced: the lock states
     * what the machine holds now, and a verified new receipt supersedes the
     * stale one instead of standing beside it as a second truth.
     */
    fun withEntry(entry: ToolLockEntry): ToolLock = ToolLock(
        schema = schema,
        entries = entries.filterNot {
            it.name == entry.name && it.version == entry.version && it.platform == entry.platform
        } + entry,
    )
}
