package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import dev.rubentxu.pipeline.v2.domain.tool.ToolLock
import dev.rubentxu.pipeline.v2.domain.tool.ToolLockEntry
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRecipe
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRelease
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * The tool provider that installs missing releases from an approved
 * catalogue through the configured installer binary.
 *
 * Acquisition tries the installed tree first, through the same reader the
 * local provider uses: a release that is present and verifies — descriptor,
 * pinned digest and, when a manifest is present, the re-digested content —
 * is handed over without the installer running, so installation happens at
 * most once per missing release on a machine and never per scope or per
 * step. Only a release that is absent reaches the installer, and only when
 * the catalogue carries an exact recipe for it on this platform, its
 * backend is allowed, and its source is an approved origin. Anything else
 * is refused with the named reason and the installer never runs.
 *
 * An installation runs in a staging workspace built for that one release:
 * an empty working directory, an environment handed over from scratch in
 * which only `PATH` survives from the parent process, and isolated data,
 * cache, config and state directories, so no configuration, hook or
 * environment file of any checkout is read. The installer receives the
 * exact tool specification of the recipe and the staging payload path, its
 * output and runtime are bounded by the catalogue limits, and cancellation
 * stops it. What it produces is then verified before anything is
 * published: the declared activation must exist inside the payload, the
 * tree must respect the size and file limits, no symlink may escape the
 * payload, and the content digest must equal both a digest the requirement
 * pins and the digest the lock recorded for this key. Only then are the
 * descriptor and the manifest written, the payload moved into the
 * installation root in one rename, and the lock entry recorded. Recording
 * rereads the current lock and merges the entry under a brief inter-process
 * exclusion, so an entry another installation recorded in the meantime
 * stands beside this one instead of being overwritten by the picture this
 * installation loaded before it started; a different entry under the same
 * key is detected and refused, never silently replaced. A refusal at any
 * of those steps publishes nothing.
 *
 * Offline mode never starts the installer and never writes the lock: it
 * distinguishes importing a release, which verifies and pins it, from
 * merely consuming one that stands installed. A release that is present
 * and verified is acquired from the lock and the tree, and a present
 * release the lock does not know is consumed as it stands, with no pin
 * created by discovery, because in reproducible mode recording a receipt
 * stays an operator act rather than a side effect of reading. Anything
 * the installer could only obtain is refused as offline-unavailable, with
 * no fallback to the network. The installer binary itself is part of the
 * receipt: when a version is pinned, the binary must report it before it
 * is asked to install.
 *
 * The provider deliberately does not run installer tasks, hooks or plugin
 * code beyond what installing the pinned tool itself executes, and it does
 * not interpret pipeline requirements beyond the domain contract: what a
 * scope asks for is a [ToolRequirement], and what it receives is a verified
 * materialization or a named refusal. The provider trusts the catalogue as the approval
 * boundary: a backend the operator allows runs the code its installer runs,
 * and the catalogue is the written record of that decision.
 */
@Suppress("LongParameterList") // Every argument is a named fact of the machine; a holder type would only rename them.
class MiseToolProvider(
    private val root: Path?,
    private val catalogue: ToolCatalogue?,
    private val limits: ToolInstallLimits = ToolInstallLimits(),
    private val lockFile: Path? = null,
    private val installerCommand: List<String> = listOf(ToolingConfiguration.DEFAULT_INSTALLER),
    private val pinnedInstallerVersion: String? = null,
    private val offline: Boolean = false,
    private val platform: ToolPlatform = ToolPlatform.current(),
    private val seededMiseLock: Path? = null,
    private val catalogueError: String? = null,
    private val cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
) : ToolProvider {

    init {
        require(installerCommand.isNotEmpty() && installerCommand.none(String::isBlank)) {
            "MiseToolProvider.installerCommand must name a binary"
        }
    }

    private val reader = InstalledToolReader(root)

    @Volatile private var installerChecked = false
    @Volatile private var installerErrorCache: String? = null

    /**
     * Acquires [requirement], installing it from the catalogue when it is absent.
     *
     * On [ToolAcquisition.Acquired] the caller owns the handle and must close
     * it when the scope that acquired it ends, on every path out of that
     * scope. Every refusal names its remedy: the catalogue, the lock, the
     * installer, the platform or the network being offline.
     */
    override fun acquire(requirement: ToolRequirement): ToolAcquisition {
        catalogueError?.let { return ToolAcquisition.Refused(ToolRefusal.CatalogueInvalid(it)) }
        val installed = reader.acquire(requirement)
        if (installed is ToolAcquisition.Acquired) {
            val aligned = catalogue?.let { alignWithLock(requirement, installed.handle.materialization.release, it) }
            return if (aligned == null) installed else ToolAcquisition.Refused(aligned)
        }
        val refusal = (installed as ToolAcquisition.Refused).reason
        if (refusal !is ToolRefusal.NotInstalled) return installed
        val approved = catalogue ?: return installed
        val recipe = approved.recipeFor(requirement.name, requirement.version, platform)
            ?: return wrongPlatform(requirement, approved)
        if (recipe.backend !in approved.allowedBackends) {
            return ToolAcquisition.Refused(ToolRefusal.BackendNotAllowed(requirement, recipe.backend))
        }
        if (!approved.sourceApproved(recipe.source)) {
            return ToolAcquisition.Refused(ToolRefusal.SourceNotApproved(requirement, recipe.source))
        }
        val lock = when (val loaded = ToolCatalogueFile.loadLock(lockFile)) {
            is LockLoad.Loaded -> loaded.lock
            is LockLoad.Failed -> return ToolAcquisition.Refused(
                ToolRefusal.CatalogueInvalid("tool lock: ${loaded.detail}"),
            )
        }
        val locked = lock.find(requirement.name, requirement.version, platform)
        if (locked != null && (locked.toolSpec != recipe.toolSpec || locked.source != recipe.source ||
                locked.backend != recipe.backend)
        ) {
            return ToolAcquisition.Refused(
                ToolRefusal.InstallationFailed(
                    requirement,
                    "the lock pins a different receipt for this tool; " +
                        "correct the lock entry or the recipe so they agree",
                ),
            )
        }
        if (offline || approved.offline) return ToolAcquisition.Refused(ToolRefusal.OfflineUnavailable(requirement))
        if (cancelled()) return ToolAcquisition.Refused(ToolRefusal.InstallationCancelled(requirement))
        installerProblem()?.let { return ToolAcquisition.Refused(ToolRefusal.InstallerUnavailable(it)) }
        val base = root ?: return installed
        return install(requirement, recipe, locked, base)
    }

    /**
     * The refusal for a key the catalogue carries only for other platforms.
     *
     * A key the catalogue does not carry at all stays a plain absence: the
     * catalogue approves installations, it does not inventory the machine.
     */
    private fun wrongPlatform(requirement: ToolRequirement, approved: ToolCatalogue): ToolAcquisition {
        val offered = approved.platformsFor(requirement.name, requirement.version)
        return if (offered.isEmpty()) {
            ToolAcquisition.Refused(ToolRefusal.NotInstalled(requirement))
        } else {
            ToolAcquisition.Refused(
                ToolRefusal.IncompatiblePlatform(requirement, offered.first().value, platform.value),
            )
        }
    }

    /**
     * Cross-checks an already-present release against the lock.
     *
     * A locked digest the present release does not carry refuses the
     * acquisition: content that disagrees with its own receipt is not the
     * content that was verified, even when it is internally consistent, and
     * a lock entry whose receipt fields disagree with the recipe refuses
     * for the same reason. The platform of the present installation is
     * checked before any pin under this platform is considered: a manifest
     * that names another platform, or content the lock recorded only for
     * another platform under the same digest, is refused as incompatible
     * instead of being pinned under the platform it was not built for.
     *
     * A release the lock does not know, but a recipe does, is recorded
     * online with the digest the reader verified, by merging against the
     * lock as it stands when the entry is recorded, so the next
     * disagreement has a receipt to disagree with. Offline the same
     * release is merely consumed: no pin is created by discovery and the
     * lock is not written. Without a recipe for this platform there is no
     * receipt to record either, and presence alone answers; without a
     * catalogue this function is not called at all.
     */
    private fun alignWithLock(
        requirement: ToolRequirement,
        release: ToolRelease,
        approved: ToolCatalogue,
    ): ToolRefusal? {
        val path = lockFile ?: return null
        val lock = when (val loaded = ToolCatalogueFile.loadLock(path)) {
            is LockLoad.Loaded -> loaded.lock
            is LockLoad.Failed -> return ToolRefusal.CatalogueInvalid("tool lock: ${loaded.detail}")
        }
        val entry = lock.find(requirement.name, requirement.version, platform)
        platformProblem(requirement, release, lock, entry != null)?.let { return it }
        val recipe = approved.recipeFor(requirement.name, requirement.version, platform)
        if (entry != null) {
            if (entry.digest != release.digest) {
                return ToolRefusal.ContentMismatch(requirement, entry.digest, release.digest)
            }
            if (recipe != null && (entry.backend != recipe.backend || entry.toolSpec != recipe.toolSpec ||
                    entry.source != recipe.source)
            ) {
                return ToolRefusal.InstallationFailed(
                    requirement,
                    "the lock pins a different receipt for this tool; " +
                        "correct the lock entry or the recipe so they agree",
                )
            }
            return null
        }
        if (recipe == null) return null
        if (offline || approved.offline) return null
        val healed = ToolLockEntry(
            name = requirement.name,
            version = requirement.version,
            platform = platform,
            backend = recipe.backend,
            toolSpec = recipe.toolSpec,
            source = recipe.source,
            digest = release.digest,
        )
        return recordEntry(
            requirement,
            path,
            healed,
            "the release is present and verified but the lock could not be written",
        )
    }

    /**
     * Why the present installation belongs to another platform, or `null`.
     *
     * The manifest is the tree's own statement of its platform and answers
     * whenever one stands; a tree the lock recorded only for another
     * platform, under the very digest this tree carries, is that other
     * platform's content by receipt. A hand-placed tree with neither
     * statement carries no platform fact to check, and is answered by the
     * remaining rules instead of by an invented one.
     */
    private fun platformProblem(
        requirement: ToolRequirement,
        release: ToolRelease,
        lock: ToolLock,
        entryKnown: Boolean,
    ): ToolRefusal? {
        val installation = root?.resolve(requirement.name)?.resolve(requirement.version)
        val manifested = installation?.resolve(MANIFEST_NAME)
        if (manifested != null && Files.isRegularFile(manifested)) {
            val manifest = ToolManifests.read(manifested)
            if (manifest != null && manifest.platform != platform.value) {
                return ToolRefusal.IncompatiblePlatform(requirement, manifest.platform, platform.value)
            }
        }
        if (entryKnown) return null
        val foreign = lock.entries.firstOrNull { candidate ->
            candidate.name == requirement.name && candidate.version == requirement.version &&
                candidate.platform != platform && candidate.digest == release.digest
        }
        return foreign?.let {
            ToolRefusal.IncompatiblePlatform(requirement, it.platform.value, platform.value)
        }
    }

    private fun install(
        requirement: ToolRequirement,
        recipe: ToolRecipe,
        locked: ToolLockEntry?,
        base: Path,
    ): ToolAcquisition {
        val staging = try {
            Files.createDirectories(base)
            Files.createTempDirectory(base, ".staging-")
        } catch (error: IOException) {
            return refusal(requirement, "the installation staging could not be created: ${error.message}")
        }
        try {
            val payload = staging.resolve("install")
            val home = staging.resolve("home")
            val config = staging.resolve("config")
            try {
                listOf(payload, home, config, staging.resolve("data"), staging.resolve("cache"),
                    staging.resolve("state"), staging.resolve("tmp")).forEach(Files::createDirectories)
                seededMiseLock?.let { seed ->
                    Files.copy(seed, config.resolve("mise.lock"), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (error: IOException) {
                return refusal(requirement, "the installation workspace could not be prepared: ${error.message}")
            }
            if (cancelled()) return ToolAcquisition.Refused(ToolRefusal.InstallationCancelled(requirement))
            val lockedMode = seededMiseLock != null
            val command = installerCommand + listOf("install-into", recipe.toolSpec, payload.toString(), "-j", "1") +
                if (lockedMode) listOf("--locked") else emptyList()
            return when (val run = InstallerProcesses.run(command, staging, installerEnvironment(staging, lockedMode), limits, cancelled)) {
                is InstallerRun.Completed ->
                    if (run.exitCode == 0) {
                        verifyAndPublish(requirement, recipe, locked, base, payload)
                    } else {
                        refusal(
                            requirement,
                            "installer exited with code ${run.exitCode}: ${tail(run.stderr.ifBlank { run.stdout })}",
                        )
                    }
                InstallerRun.TimedOut ->
                    ToolAcquisition.Refused(ToolRefusal.InstallationTimedOut(requirement, limits.timeoutSeconds))
                InstallerRun.Cancelled -> ToolAcquisition.Refused(ToolRefusal.InstallationCancelled(requirement))
                InstallerRun.OutputExceeded -> refusal(
                    requirement,
                    "installer output exceeded the allowed ${limits.maxOutputBytes} bytes",
                )
                is InstallerRun.StartFailed -> ToolAcquisition.Refused(ToolRefusal.InstallerUnavailable(run.detail))
            }
        } finally {
            deleteQuietly(staging)
        }
    }

    private fun verifyAndPublish(
        requirement: ToolRequirement,
        recipe: ToolRecipe,
        locked: ToolLockEntry?,
        base: Path,
        payload: Path,
    ): ToolAcquisition {
        if (cancelled()) return ToolAcquisition.Refused(ToolRefusal.InstallationCancelled(requirement))
        val manifest = when (val produced = verifyProduced(requirement, recipe, locked, payload)) {
            is Produced.Refused -> return ToolAcquisition.Refused(produced.reason)
            is Produced.Ready -> produced.manifest
        }
        try {
            writeDescriptor(payload, recipe, manifest.digest)
            ToolManifests.write(payload.resolve(MANIFEST_NAME), manifest)
        } catch (error: IOException) {
            return refusal(requirement, "the installation receipts could not be written: ${error.message}")
        }
        val target = base.resolve(recipe.name).resolve(recipe.version)
        if (Files.exists(target)) {
            return existingOutcome(requirement, recipe, manifest.digest)
        }
        try {
            Files.createDirectories(target.parent)
            try {
                Files.move(payload, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (error: AtomicMoveNotSupportedException) {
                Files.move(payload, target)
            }
        } catch (error: IOException) {
            return refusal(requirement, "the verified installation could not be published: ${error.message}")
        }
        persistLock(requirement, recipe, manifest.digest)?.let { return ToolAcquisition.Refused(it) }
        return reader.acquire(requirement)
    }

    /**
     * The answer when another installation already occupies the target.
     *
     * The staging payload is discarded by the caller either way. Equal
     * content is reused and locked; different content is a provenance
     * disagreement, named with both digests instead of resolved by
     * overwriting what was already there.
     */
    private fun existingOutcome(
        requirement: ToolRequirement,
        recipe: ToolRecipe,
        producedDigest: Digest,
    ): ToolAcquisition {
        val existing = reader.acquire(requirement)
        if (existing !is ToolAcquisition.Acquired) return existing
        val present = existing.handle.materialization.release.digest
        if (present != producedDigest) {
            return ToolAcquisition.Refused(ToolRefusal.ContentMismatch(requirement, producedDigest, present))
        }
        persistLock(requirement, recipe, producedDigest)?.let { return ToolAcquisition.Refused(it) }
        return existing
    }

    private fun persistLock(
        requirement: ToolRequirement,
        recipe: ToolRecipe,
        digest: Digest,
    ): ToolRefusal? {
        val path = lockFile ?: return null
        val entry = ToolLockEntry(recipe.name, recipe.version, platform, recipe.backend, recipe.toolSpec, recipe.source, digest)
        return recordEntry(
            requirement,
            path,
            entry,
            "the release was installed and verified but the lock could not be written",
        )
    }

    /**
     * Records [entry] by merging it into the lock as it stands now.
     *
     * An entry another writer recorded meanwhile is kept beside this one,
     * and the identical entry is already recorded; a different entry under
     * the same key is a conflict that replaces nothing and is refused here
     * with both digests named when they differ. A lock that cannot be
     * excluded or written refuses with the previous lock standing whole.
     */
    private fun recordEntry(
        requirement: ToolRequirement,
        path: Path,
        entry: ToolLockEntry,
        writeFailure: String,
    ): ToolRefusal? = when (val merged = ToolCatalogueFile.mergeLockEntry(path, entry)) {
        is LockMerge.Written, LockMerge.AlreadyPresent -> null
        is LockMerge.Conflict -> if (merged.existing.digest != entry.digest) {
            ToolRefusal.ContentMismatch(requirement, merged.existing.digest, entry.digest)
        } else {
            ToolRefusal.InstallationFailed(
                requirement,
                "the lock pins a different receipt for this tool; " +
                    "correct the lock entry or the recipe so they agree",
            )
        }
        is LockMerge.Failed -> ToolRefusal.InstallationFailed(requirement, "$writeFailure: ${merged.detail}")
    }

    private sealed interface Produced {
        data class Ready(val manifest: ToolManifest) : Produced
        data class Refused(val reason: ToolRefusal) : Produced
    }

    private fun verifyProduced(
        requirement: ToolRequirement,
        recipe: ToolRecipe,
        locked: ToolLockEntry?,
        payload: Path,
    ): Produced {
        activationProblem(payload, recipe)?.let { detail ->
            return Produced.Refused(ToolRefusal.InstallationFailed(requirement, detail))
        }
        val files = when (val walk = ToolManifests.walk(payload, limits)) {
            is TreeWalk.Walked -> walk.files
            is TreeWalk.EscapingLink -> return Produced.Refused(
                ToolRefusal.NotRelocatable(
                    requirement,
                    "path '${walk.path}' is a symlink out of the installation",
                ),
            )
            is TreeWalk.OverQuota -> return Produced.Refused(ToolRefusal.InstallationFailed(requirement, walk.detail))
            is TreeWalk.Failed -> return Produced.Refused(
                ToolRefusal.InstallationFailed(requirement, "the produced tree could not be verified: ${walk.detail}"),
            )
        }
        if (files.isEmpty()) {
            return Produced.Refused(ToolRefusal.InstallationFailed(requirement, "the installer produced no files"))
        }
        val digest = ToolManifests.digestOf(files)
        val pinned = requirement.digest
        if (pinned != null && pinned != digest) {
            return Produced.Refused(ToolRefusal.ContentMismatch(requirement, pinned, digest))
        }
        if (locked != null && locked.digest != digest) {
            return Produced.Refused(ToolRefusal.ContentMismatch(requirement, locked.digest, digest))
        }
        return Produced.Ready(ToolManifest(recipe.name, recipe.version, platform.value, digest, files))
    }

    private fun activationProblem(payload: Path, recipe: ToolRecipe): String? {
        val rootPath = payload.toAbsolutePath().normalize()
        for (directory in recipe.binDirs) {
            val resolved = containedPath(rootPath, directory)
                ?: return "declared bin directory '$directory' escapes the installation"
            if (!Files.isDirectory(resolved)) return "declared bin directory '$directory' was not produced"
        }
        for ((variable, relative) in recipe.exports) {
            val resolved = containedPath(rootPath, relative)
                ?: return "declared export '$variable' target '$relative' escapes the installation"
            if (!Files.exists(resolved)) return "declared export '$variable' target '$relative' was not produced"
        }
        for (executable in recipe.executables) {
            val resolved = containedPath(rootPath, executable)
                ?: return "declared executable '$executable' escapes the installation"
            if (!Files.isRegularFile(resolved)) return "declared executable '$executable' was not produced"
            if (!Files.isExecutable(resolved)) return "declared executable '$executable' is not executable"
        }
        return null
    }

    private fun writeDescriptor(payload: Path, recipe: ToolRecipe, digest: Digest) {
        val descriptor = buildJsonObject {
            put("name", JsonPrimitive(recipe.name))
            put("version", JsonPrimitive(recipe.version))
            put("digest", JsonPrimitive(digest.value))
            put("binDirs", buildJsonArray { recipe.binDirs.forEach { add(JsonPrimitive(it)) } })
            put("exports", buildJsonObject {
                for ((variable, relative) in recipe.exports) put(variable, JsonPrimitive(relative))
            })
        }
        Files.writeString(payload.resolve(TOOL_DESCRIPTOR_NAME), descriptor.toString() + "\n")
    }

    /**
     * The environment an installation runs with: `PATH` from the parent
     * process and nothing else, with every writable root of the installer
     * pointed inside staging.
     *
     * Handing the environment over from scratch is what keeps a checkout's
     * configuration, hooks and variables out of the installation: the
     * installer cannot read what was never given to it, and its working
     * directory holds no project file to discover.
     */
    private fun installerEnvironment(staging: Path, lockedMode: Boolean): Map<String, String> {
        val environment = LinkedHashMap<String, String>()
        System.getenv("PATH")?.let { environment["PATH"] = it }
        environment["HOME"] = staging.resolve("home").toString()
        environment["TMPDIR"] = staging.resolve("tmp").toString()
        environment["MISE_DATA_DIR"] = staging.resolve("data").toString()
        environment["MISE_CACHE_DIR"] = staging.resolve("cache").toString()
        environment["MISE_CONFIG_DIR"] = staging.resolve("config").toString()
        environment["MISE_STATE_DIR"] = staging.resolve("state").toString()
        environment["XDG_DATA_HOME"] = staging.resolve("data").toString()
        environment["XDG_CACHE_HOME"] = staging.resolve("cache").toString()
        environment["XDG_CONFIG_HOME"] = staging.resolve("config").toString()
        environment["XDG_STATE_HOME"] = staging.resolve("state").toString()
        // The pinned installer defines this switch as a boolean: "1" enables its
        // whole paranoid behaviour (trusted-config checks, plugin trust and
        // provenance re-verification), and any other shape refuses to start.
        environment["MISE_PARANOID"] = "1"
        if (lockedMode) environment["MISE_LOCKED"] = "1"
        return environment
    }

    private fun installerProblem(): String? {
        if (installerChecked) return installerErrorCache
        synchronized(this) {
            if (installerChecked) return installerErrorCache
            installerErrorCache = probeInstallerVersion()
            installerChecked = true
            return installerErrorCache
        }
    }

    private fun probeInstallerVersion(): String? {
        val versionLimits = limits.copy(
            timeoutSeconds = minOf(limits.timeoutSeconds, VERSION_TIMEOUT_SECONDS),
            maxOutputBytes = VERSION_MAX_OUTPUT_BYTES,
            maxInstalledBytes = 1L,
            maxInstalledFiles = 1,
        )
        val workspace = try {
            Files.createTempDirectory("pipelinek-tooling-version-")
        } catch (error: IOException) {
            return "the installer version workspace could not be created: ${error.message}"
        }
        try {
            val environment = LinkedHashMap<String, String>()
            System.getenv("PATH")?.let { environment["PATH"] = it }
            environment["HOME"] = workspace.resolve("home").toString()
            Files.createDirectories(workspace.resolve("home"))
            val run = InstallerProcesses.run(
                installerCommand + "--version",
                workspace,
                environment,
                versionLimits,
                cancelled,
            )
            return when (run) {
                is InstallerRun.Completed -> {
                    if (run.exitCode != 0) {
                        "installer '${installerCommand.first()}' answered --version with exit code ${run.exitCode}"
                    } else {
                        val reported = run.stdout.lineSequence().firstOrNull()
                            ?.trim()?.split(' ', '\t')?.firstOrNull{ it.isNotBlank() }
                        val pin = pinnedInstallerVersion
                        when {
                            reported.isNullOrBlank() -> "installer --version printed no readable version"
                            pin != null && !reported.startsWith(pin) ->
                                "installer reports version '$reported' but '$pin' is pinned"
                            else -> null
                        }
                    }
                }
                InstallerRun.TimedOut ->
                    "installer did not answer --version within ${versionLimits.timeoutSeconds} seconds"
                InstallerRun.Cancelled -> "the installer version check was cancelled"
                InstallerRun.OutputExceeded -> "installer --version exceeded its output quota"
                is InstallerRun.StartFailed -> run.detail
            }
        } catch (error: IOException) {
            return "the installer version check could not run: ${error.message}"
        } finally {
            deleteQuietly(workspace)
        }
    }

    private fun refusal(requirement: ToolRequirement, detail: String): ToolAcquisition =
        ToolAcquisition.Refused(ToolRefusal.InstallationFailed(requirement, detail))

    private fun tail(text: String): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= TAIL_LENGTH) flat else flat.takeLast(TAIL_LENGTH)
    }

    private fun deleteQuietly(directory: Path) {
        try {
            directory.toFile().deleteRecursively()
        } catch (error: RuntimeException) {
            // Staging cleanup is best effort; a leftover workspace holds no receipt.
        }
    }

    /** The configuration entry point and the bounds of the version probe. */
    companion object {
        private const val VERSION_TIMEOUT_SECONDS: Long = 30L
        private const val VERSION_MAX_OUTPUT_BYTES: Long = 65_536L
        private const val TAIL_LENGTH: Int = 500

        /**
         * The provider the machine configuration names.
         *
         * The root, catalogue, lock, installer and offline facts are read
         * through [ToolingConfiguration]; a catalogue that cannot be read
         * is carried as a named refusal on every acquisition instead of
         * failing the composition that built the provider. With no
         * catalogue configured, the provider answers exactly like the
         * local reader over the same root: the lock then carries no policy
         * to apply, no pin is checked, created or refused and the offline
         * fact has no catalogue to bind to, so presence in the installed
         * tree, verified by the reader, is the whole answer.
         */
        fun fromEnvironment(): MiseToolProvider {
            val cataloguePath = ToolingConfiguration.cataloguePath()
            var catalogue: ToolCatalogue? = null
            var limits = ToolInstallLimits()
            var error: String? = null
            if (cataloguePath != null) {
                when (val loaded = ToolCatalogueFile.loadCatalogue(cataloguePath)) {
                    is CatalogueLoad.Loaded -> {
                        catalogue = loaded.catalogue
                        limits = loaded.limits
                    }
                    is CatalogueLoad.Failed -> error = loaded.detail
                }
            }
            val lockPath = ToolingConfiguration.lockPath()
                ?: cataloguePath?.toAbsolutePath()?.parent?.resolve("tool-lock.json")
                ?: ToolingConfiguration.installedRoot()?.resolve("tool-lock.json")
            return MiseToolProvider(
                root = ToolingConfiguration.installedRoot(),
                catalogue = catalogue,
                limits = limits,
                lockFile = lockPath,
                installerCommand = ToolingConfiguration.installerCommand(),
                pinnedInstallerVersion = ToolingConfiguration.pinnedInstallerVersion(),
                offline = ToolingConfiguration.offlineRequested(),
                seededMiseLock = ToolingConfiguration.installerLockPath(),
                catalogueError = error,
            )
        }
    }
}
