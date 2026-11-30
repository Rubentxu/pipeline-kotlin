package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.step.artifact.AuthorizedFileDescriptor
import dev.rubentxu.pipeline.v2.domain.step.artifact.ExecutablePermissionPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationError
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationOutcome
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationPlan
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationRequest
import dev.rubentxu.pipeline.v2.domain.step.artifact.WorkspaceFileMaterializer
import dev.rubentxu.pipeline.v2.domain.step.artifact.WorkspaceMaterializationPlanner
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.runtime.capture.StashImportManifest
import dev.rubentxu.pipeline.v2.runtime.materialization.LocalWorkspaceFileMaterializer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Comparator

/**
 * Places the stashes a run is started with in the run's own stash store, before its first
 * stage, so the run's `unstash` restores them exactly as it restores a stash the run took.
 *
 * Each directory is a stash import in the published [StashImportManifest] format. An import
 * becomes the first generation of its name in `<controlRoot>/stashes/<runId>/`, with the
 * same record and the same published reference a stash writes, and the bytes are placed by
 * the workspace file materializer: it is the one implementation of confinement, collisions
 * and permissions, so a path that leaves the stash, two files on one path, a size or digest
 * that is not the declared one, or a file in the import that is a link is refused by the
 * same code that refuses it everywhere else. A file is placed executable only when the
 * import declares it so; any other permission its bytes carried is not inherited.
 *
 * The import is all or nothing: a refusal removes every stash this call placed, and the run
 * starts with none of them. A name the run already holds is accepted only when its first
 * generation records exactly the declared files — the same import delivered again to a run
 * that is resumed — and refused as a collision otherwise.
 *
 * It does not emit events, does not touch the workspace, and does not change what `stash`
 * and `unstash` do inside the run.
 */
class StashImporter(
    private val controlDirRoot: Path,
    private val runId: String,
    private val materializer: WorkspaceFileMaterializer = LocalWorkspaceFileMaterializer(),
) {

    /**
     * Imports every directory of [directories], in order, or none of them.
     *
     * Never throws for an import it cannot honour: the refusal names the directory and the
     * fact that stopped it.
     */
    fun import(directories: List<Path>): StashImportOutcome {
        if (directories.isEmpty()) return StashImportOutcome.Imported(emptyList())
        unnameableRunIdReason(runId, "import a stash")?.let { reason ->
            return StashImportOutcome.Refused(directories.first(), reason, StashImportRefusalKind.INVALID)
        }
        val declared = when (val read = readAll(directories)) {
            is Declared.Refused -> return read.refusal
            is Declared.Read -> read.imports
        }
        val placed = mutableListOf<Path>()
        val imported = mutableListOf<String>()
        for (declaration in declared) {
            when (val outcome = importOne(declaration)) {
                is One.Placed -> {
                    placed.add(outcome.nameDir)
                    imported += declaration.manifest.name
                }
                One.AlreadyHeld -> imported += declaration.manifest.name
                is One.Refused -> {
                    placed.forEach(::deleteTree)
                    return StashImportOutcome.Refused(declaration.directory, outcome.reason, outcome.kind)
                }
            }
        }
        return StashImportOutcome.Imported(imported)
    }

    private fun readAll(directories: List<Path>): Declared {
        val imports = mutableListOf<Declaration>()
        for (directory in directories) {
            val manifest = try {
                StashImportManifest.readFrom(directory)
            } catch (e: IOException) {
                return refusedRead(directory, "the import document cannot be read: ${e.message}")
            } catch (e: IllegalArgumentException) {
                return refusedRead(directory, "the import document is malformed: ${e.message}")
            }
            nameRefusal(manifest.name)?.let { return refusedRead(directory, it) }
            if (manifest.files.isEmpty()) return refusedRead(directory, "the import of '${manifest.name}' carries no file")
            if (imports.any { it.manifest.name == manifest.name }) {
                return refusedRead(directory, "the stash '${manifest.name}' is imported twice", StashImportRefusalKind.COLLISION)
            }
            imports += Declaration(directory, manifest)
        }
        return Declared.Read(imports)
    }

    private fun importOne(declaration: Declaration): One {
        val manifest = declaration.manifest
        val nameDir = controlDirRoot.resolve(STASHES_DIR).resolve(runId).resolve(manifest.name)
        if (Files.exists(nameDir, LinkOption.NOFOLLOW_LINKS)) {
            return if (firstGenerationRecords(nameDir, manifest)) {
                One.AlreadyHeld
            } else {
                One.Refused(
                    "the run already holds a stash named '${manifest.name}' with other content",
                    StashImportRefusalKind.COLLISION,
                )
            }
        }
        val generationDir = nameDir.resolve(StashStoreLayout.generationDir(FIRST_GENERATION))
        val snapshot = generationDir.resolve(StashStoreLayout.SNAPSHOT_DIR).toAbsolutePath().normalize()
        val request = MaterializationRequest(
            location = ExecutionLocation(WorkspaceLease.Managed(snapshot), snapshot),
            files = descriptorsOf(declaration) ?: return One.Refused(
                "a file path of the import cannot name a file",
                StashImportRefusalKind.INVALID,
            ),
            policy = MaterializationPolicy(executablePolicy = ExecutablePermissionPolicy.ALLOW_AUTHORIZED),
        )
        val plan = WorkspaceMaterializationPlanner.plan(request)
        if (plan is MaterializationPlan.Rejected) return refusalOf(plan.error)
        sourceEscape(declaration, request.files)?.let { return One.Refused(it, StashImportRefusalKind.INVALID) }
        return try {
            Files.createDirectories(snapshot)
            when (val outcome = materializer.materialize(request)) {
                is MaterializationOutcome.Failed -> {
                    deleteTree(nameDir)
                    refusalOf(outcome.error)
                }
                is MaterializationOutcome.Materialized -> {
                    publish(manifest.name, nameDir, generationDir, outcome)
                    One.Placed(nameDir)
                }
            }
        } catch (e: IOException) {
            deleteTree(nameDir)
            One.Refused("the stash '${manifest.name}' could not be placed: ${e.message}", StashImportRefusalKind.IO)
        }
    }

    /** Writes the record of the placed generation and moves the reference to it. */
    private fun publish(name: String, nameDir: Path, generationDir: Path, placed: MaterializationOutcome.Materialized) {
        val rows = placed.files.map { file ->
            CaptureReceipt(
                captureId = ArtifactId.mint(),
                runId = runId,
                stageName = IMPORT_STAGE_NAME,
                name = ArtifactName(file.relativeDestination),
                blobId = BlobId(file.sha256),
                size = file.sizeBytes,
            )
        }
        StashManifest(name = name, generation = FIRST_GENERATION, rows = rows).writeTo(generationDir)
        StashStoreLayout.publishCurrentPointer(nameDir, StashStoreLayout.generationDir(FIRST_GENERATION))
    }

    private fun descriptorsOf(declaration: Declaration): List<AuthorizedFileDescriptor>? {
        val filesRoot = declaration.directory.resolve(StashImportManifest.FILES_DIR)
        return try {
            declaration.manifest.files.map { entry ->
                AuthorizedFileDescriptor(
                    sourcePath = filesRoot.resolve(entry.relPath),
                    relativeDestination = entry.relPath,
                    expectedSizeBytes = entry.sizeBytes,
                    expectedSha256 = entry.sha256,
                    executable = entry.executable,
                )
            }
        } catch (e: InvalidPathException) {
            null
        }
    }

    /**
     * Why a source of the import resolves outside the import's own files directory, or null
     * when none does. A source that is absent is left to the materializer, which refuses it as
     * an invalid source; one that exists is read only from inside the directory, so a link
     * planted anywhere on its path cannot hand the run a file from elsewhere.
     */
    private fun sourceEscape(declaration: Declaration, files: List<AuthorizedFileDescriptor>): String? {
        val filesRoot = declaration.directory.resolve(StashImportManifest.FILES_DIR)
        if (!Files.isDirectory(filesRoot, LinkOption.NOFOLLOW_LINKS)) {
            return "the import directory carries no '${StashImportManifest.FILES_DIR}' directory"
        }
        val filesRootReal = filesRoot.toRealPath()
        for (file in files) {
            if (!Files.exists(file.sourcePath, LinkOption.NOFOLLOW_LINKS)) continue
            val real = try {
                file.sourcePath.toRealPath()
            } catch (e: IOException) {
                return "the file '${file.relativeDestination}' of the import cannot be resolved: ${e.message}"
            }
            if (!real.startsWith(filesRootReal)) {
                return "the file '${file.relativeDestination}' of the import resolves outside the import directory"
            }
        }
        return null
    }

    /**
     * True when the first generation of [nameDir] records exactly the files [manifest]
     * declares, by path, digest and size.
     */
    private fun firstGenerationRecords(nameDir: Path, manifest: StashImportManifest): Boolean {
        val recorded = try {
            StashManifest.readFrom(nameDir.resolve(StashStoreLayout.generationDir(FIRST_GENERATION)))
        } catch (e: Exception) {
            return false
        }
        val held = recorded.rows.map { Triple(it.name.value, it.blobId.value, it.size) }.toSet()
        val declared = manifest.files.map { Triple(it.relPath, it.sha256, it.sizeBytes) }.toSet()
        return held == declared
    }

    private fun refusalOf(error: MaterializationError): One.Refused = One.Refused(
        describe(error),
        when (error) {
            is MaterializationError.ChecksumMismatch, is MaterializationError.SizeMismatch -> StashImportRefusalKind.INTEGRITY
            is MaterializationError.DestinationCollision, is MaterializationError.DestinationIsDirectory,
            is MaterializationError.DuplicateDestination,
            -> StashImportRefusalKind.COLLISION
            is MaterializationError.IoFailure -> StashImportRefusalKind.IO
            else -> StashImportRefusalKind.INVALID
        },
    )

    private fun describe(error: MaterializationError): String = when (error) {
        is MaterializationError.InvalidDestination -> "the path '${error.destination}' is not a relative path: ${error.reason}"
        is MaterializationError.PathTraversalRejected -> "the path '${error.destination}' leaves the stash"
        is MaterializationError.SymlinkRejected -> "a symbolic link stands in the way (${error.role}: ${error.path.fileName})"
        is MaterializationError.HardlinkRejected -> "a file with ${error.linkCount} hard links stands in the way (${error.role})"
        is MaterializationError.InvalidSource -> "the file '${error.source.fileName}' of the import: ${error.reason}"
        is MaterializationError.SizeMismatch ->
            "the file '${error.source.fileName}' holds ${error.actualBytes} bytes, the import declares ${error.expectedBytes}"
        is MaterializationError.ChecksumMismatch ->
            "the file '${error.source.fileName}' digests to ${error.actualSha256}, the import declares ${error.expectedSha256}"
        is MaterializationError.DestinationCollision -> "two files of the import land on '${error.destination.fileName}'"
        is MaterializationError.DestinationIsDirectory -> "a file of the import lands on the directory '${error.destination.fileName}'"
        is MaterializationError.DuplicateDestination -> "the path '${error.relativeDestination}' is declared twice"
        is MaterializationError.ExecutableNotAuthorized -> "the file '${error.relativeDestination}' may not be executable"
        is MaterializationError.IoFailure -> "the files could not be placed: ${error.reason}"
    }

    private fun refusedRead(
        directory: Path,
        reason: String,
        kind: StashImportRefusalKind = StashImportRefusalKind.INVALID,
    ): Declared = Declared.Refused(StashImportOutcome.Refused(directory, reason, kind))

    private fun deleteTree(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private class Declaration(val directory: Path, val manifest: StashImportManifest)

    private sealed interface Declared {
        class Read(val imports: List<Declaration>) : Declared
        class Refused(val refusal: StashImportOutcome.Refused) : Declared
    }

    private sealed interface One {
        class Placed(val nameDir: Path) : One
        data object AlreadyHeld : One
        class Refused(val reason: String, val kind: StashImportRefusalKind) : One
    }

    private companion object {
        const val STASHES_DIR = "stashes"
        const val FIRST_GENERATION = 1

        /**
         * The stage a receipt of an imported file names. The import happens before any stage
         * of the run, and a receipt needs one to name.
         */
        const val IMPORT_STAGE_NAME = "stash-import"

        /** What `unstash` refuses in a stash name, so an import under it could never be restored. */
        val NAME_FORBIDDEN_CHARACTERS = setOf('/', '\\', '\u0000', '\n', '\r')

        /** Why [name] cannot name one directory of the stash store, or null when it can. */
        fun nameRefusal(name: String): String? =
            if (name == "." || name == ".." || name.any { it in NAME_FORBIDDEN_CHARACTERS }) {
                "the stash name '$name' is not a single path segment"
            } else {
                null
            }
    }
}

/** What an import of stashes did. */
sealed interface StashImportOutcome {

    /** Every import was placed, or was already held identically; [names] are the stashes, in order. */
    data class Imported(val names: List<String>) : StashImportOutcome

    /**
     * Nothing was placed: the import of [directory] was refused for [reason], a sentence an
     * operator can act on, and [kind] says what kind of fact it is.
     */
    data class Refused(val directory: Path, val reason: String, val kind: StashImportRefusalKind) : StashImportOutcome
}

/** The kind of fact a refused import stopped on. */
enum class StashImportRefusalKind {
    /** The import is not well formed, or a path, a name or a link leaves what it may reach. */
    INVALID,

    /** Two files, or two imports, claim one place; or the run already holds the name with other content. */
    COLLISION,

    /** A file's bytes are not the size or the digest the import declares. */
    INTEGRITY,

    /** The store could not be written. */
    IO,
}
