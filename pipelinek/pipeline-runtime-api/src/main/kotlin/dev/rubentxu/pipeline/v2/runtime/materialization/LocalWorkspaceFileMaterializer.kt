package dev.rubentxu.pipeline.v2.runtime.materialization

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.step.artifact.CollisionPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.ExecutablePermissionPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationError
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationOutcome
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationPlan
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationPolicy
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializationRequest
import dev.rubentxu.pipeline.v2.domain.step.artifact.MaterializedFile
import dev.rubentxu.pipeline.v2.domain.step.artifact.PlannedMaterializationEntry
import dev.rubentxu.pipeline.v2.domain.step.artifact.WorkspaceFileMaterializer
import dev.rubentxu.pipeline.v2.domain.step.artifact.WorkspaceMaterializationPlanner
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.PathResolution
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspacePathResolver
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * The id under which a build advertises the workspace file materializer.
 *
 * A consumer asks the build's capability catalogue for this id before it relies on
 * [LocalWorkspaceFileMaterializer]: a build that does not list it has no materializer to
 * offer, and the consumer refuses explicitly instead of carrying its own copy of the
 * confinement, collision and permission rules. The `v1` is the version of the contract
 * negotiated: [dev.rubentxu.pipeline.v2.domain.step.artifact.WorkspaceFileMaterializer]
 * with its request, policy, outcome and error vocabulary.
 */
const val WORKSPACE_FILE_MATERIALIZER_CAPABILITY_ID: String = "workspace.file.materialize.v1"

/**
 * The one implementation of workspace confinement, collisions and executable permissions.
 * Consumers resolve it from the published runtime API; they do not mirror it.
 *
 * Effectful adapter implementing [WorkspaceFileMaterializer] on the local filesystem.
 *
 * Enforces:
 * - pure path, traversal, permission, and duplicate validation via [WorkspaceMaterializationPlanner];
 * - symlink and hardlink rejection on source, destination, and destination parent directories;
 * - real-path workspace confinement via [WorkspacePathResolver.rejectSymlinkEscape];
 * - atomic staging in temporary files with size and SHA-256 verification before commit;
 * - rollback of all committed/backed-up destinations and cleanup of staging files on failure;
 * - the source's POSIX mode intersected with the authorized base (`0755` only when authorized
 *   by both descriptor and policy, `0644` otherwise), so private modes survive the restore
 *   without the grant ever widening beyond that base.
 *
 * Authority over a destination is held by directory identity, not by name alone. Every parent
 * directory and every staging, backup and committed file is pinned to the identity the
 * filesystem reports for it (`BasicFileAttributes.fileKey()`, which follows the inode across a
 * rename) at the moment the materializer creates or judges it, and each later move, restore or
 * delete by name first proves that the pinned parent chain and file are still the ones judged.
 * Repeating a `Path` judgement is never presented as an atomic guard: a swap that lands inside
 * the final filesystem operation itself stays a documented residual race, which is why the
 * precondition below is part of the contract rather than a hope.
 *
 * Concurrency precondition: during `materialize` no other writer renames, replaces or links a
 * workspace ancestor, a destination parent or a destination of the request. Observance of that
 * precondition is enforced, never assumed silently: when a pinned identity no longer matches,
 * the operation that needed the name is refused, the batch fails with the typed error of the
 * refusal (`SymlinkRejected` for a lost parent, `IoFailure` for a changed file), files owned by
 * another writer are left untouched, and the materializer's own temporary files stay accounted
 * where they lie instead of being deleted through a name that no longer leads to them. On a
 * filesystem that reports no file key the pin degrades to the same no-follow directory judgement
 * used by the preflight, and the precondition carries the rest.
 */
class LocalWorkspaceFileMaterializer internal constructor(
    private val stagingCopier: StagingCopier,
    private val fileMover: FileMover,
) : WorkspaceFileMaterializer {

    constructor() : this(
        stagingCopier = StagingCopier(::defaultCopyToStaging),
        fileMover = FileMover(::defaultMoveFile),
    )

    internal fun interface StagingCopier {
        fun copy(source: Path, stagingFile: Path)
    }

    internal fun interface FileMover {
        fun move(source: Path, destination: Path)
    }

    override fun materialize(request: MaterializationRequest): MaterializationOutcome {
        val entries = when (val plan = WorkspaceMaterializationPlanner.plan(request)) {
            is MaterializationPlan.Rejected -> return MaterializationOutcome.Failed(plan.error)
            is MaterializationPlan.Planned -> plan.entries
        }
        if (entries.isEmpty()) {
            return MaterializationOutcome.Materialized(emptyList())
        }

        val workspaceRoot = request.location.workspace.root.normalize()
        val workspaceRootReal = resolveWorkspaceRoot(request.location)
            ?: return MaterializationOutcome.Failed(
                MaterializationError.SymlinkRejected(workspaceRoot, "workspace-root"),
            )

        val preflightError = validateAllFilesystemPreconditions(
            location = request.location,
            workspaceRootReal = workspaceRootReal,
            entries = entries,
            policy = request.policy,
        )
        if (preflightError != null) {
            return MaterializationOutcome.Failed(preflightError)
        }

        return stageVerifyAndCommit(entries, request.policy, workspaceRoot, workspaceRootReal)
    }

    private fun resolveWorkspaceRoot(location: ExecutionLocation): Path? {
        val root = location.workspace.root.normalize()
        if (Files.isSymbolicLink(root)) {
            return null
        }
        Files.createDirectories(root)
        val rootReal = realPathOf(root)
        if (Files.isSymbolicLink(location.cwd)) {
            return null
        }
        val cwdReal = realPathOf(location.cwd)
        if (WorkspacePathResolver.rejectSymlinkEscape(cwdReal, rootReal) is PathResolution.Rejected) {
            return null
        }
        return rootReal
    }

    private fun validateAllFilesystemPreconditions(
        location: ExecutionLocation,
        workspaceRootReal: Path,
        entries: List<PlannedMaterializationEntry>,
        policy: MaterializationPolicy,
    ): MaterializationError? {
        val root = location.workspace.root.normalize()
        val base = WorkspacePathResolver.baseFor(location, policy.anchor).normalize()
        val baseCheck = validateAncestorChain(root, base)
        if (baseCheck != null) return baseCheck

        for (entry in entries) {
            val sourceError = validateSource(entry.descriptor.sourcePath)
            if (sourceError != null) return sourceError

            val destError = validateDestination(
                workspaceRoot = root,
                workspaceRootReal = workspaceRootReal,
                destination = entry.resolvedDestination,
                policy = policy,
            )
            if (destError != null) return destError
        }
        return null
    }

    private fun validateSource(source: Path): MaterializationError? {
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
            return MaterializationError.InvalidSource(source, "source file does not exist")
        }
        if (Files.isSymbolicLink(source)) {
            return MaterializationError.SymlinkRejected(source, "source")
        }
        val parent = source.parent
        if (parent != null && Files.isSymbolicLink(parent)) {
            return MaterializationError.SymlinkRejected(parent, "source-parent")
        }
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            return MaterializationError.InvalidSource(source, "source is not a regular file")
        }
        val links = linkCountOf(source)
        if (links != null && links > 1) {
            return MaterializationError.HardlinkRejected(source, links, "source")
        }
        return null
    }

    private fun validateDestination(
        workspaceRoot: Path,
        workspaceRootReal: Path,
        destination: Path,
        policy: MaterializationPolicy,
    ): MaterializationError? {
        val parent = destination.parent ?: workspaceRoot
        val ancestorError = validateAncestorChain(workspaceRoot, parent)
        if (ancestorError != null) return ancestorError

        val destReal = realPathOf(destination)
        if (WorkspacePathResolver.rejectSymlinkEscape(destReal, workspaceRootReal) is PathResolution.Rejected) {
            return MaterializationError.SymlinkRejected(destination, "destination-escape")
        }

        if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        if (Files.isSymbolicLink(destination)) {
            return MaterializationError.SymlinkRejected(destination, "destination")
        }
        if (Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)) {
            return MaterializationError.DestinationIsDirectory(destination)
        }
        val links = linkCountOf(destination)
        if (links != null && links > 1) {
            return MaterializationError.HardlinkRejected(destination, links, "destination")
        }
        if (policy.collisionPolicy == CollisionPolicy.REJECT) {
            return MaterializationError.DestinationCollision(destination)
        }
        return null
    }

    private fun validateAncestorChain(workspaceRoot: Path, targetDir: Path): MaterializationError? {
        val normRoot = workspaceRoot.normalize()
        val normTarget = targetDir.normalize()
        if (!normTarget.startsWith(normRoot)) {
            return MaterializationError.SymlinkRejected(targetDir, "destination-parent")
        }
        val rel = normRoot.relativize(normTarget)
        var current = normRoot
        for (segment in rel) {
            if (segment.toString().isEmpty()) continue
            current = current.resolve(segment)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                return MaterializationError.SymlinkRejected(current, "destination-parent")
            }
        }
        return null
    }

    private fun stageVerifyAndCommit(
        entries: List<PlannedMaterializationEntry>,
        policy: MaterializationPolicy,
        workspaceRoot: Path,
        workspaceRootReal: Path,
    ): MaterializationOutcome {
        val createdDirs = mutableListOf<PinnedSegment>()
        val staged = mutableListOf<StagedEntry>()
        try {
            for (entry in entries) {
                val stagedEntry = stageAndVerifyEntry(entry, policy, createdDirs, workspaceRoot, workspaceRootReal)
                when (stagedEntry) {
                    is StageResult.Failure -> {
                        cleanupStagingAndDirs(staged, createdDirs)
                        return MaterializationOutcome.Failed(stagedEntry.error)
                    }
                    is StageResult.Success -> staged.add(stagedEntry.entry)
                }
            }
            return commitWithRollback(staged, createdDirs, workspaceRoot, workspaceRootReal)
        } catch (e: IOException) {
            cleanupStagingAndDirs(staged, createdDirs)
            return MaterializationOutcome.Failed(
                MaterializationError.IoFailure(null, e.message ?: "I/O failure during staging"),
            )
        }
    }

    private fun stageAndVerifyEntry(
        entry: PlannedMaterializationEntry,
        policy: MaterializationPolicy,
        createdDirs: MutableList<PinnedSegment>,
        workspaceRoot: Path,
        workspaceRootReal: Path,
    ): StageResult {
        val dest = entry.resolvedDestination
        val parent = dest.parent
        // The preflight judged the parent chain earlier; a directory swapped for a
        // link since then must be refused HERE, before anything is created through
        // it. The check repeats after creation too, so a swap that raced the creation
        // of the directories is still refused before the staging file exists.
        revalidateDestinationParent(workspaceRoot, workspaceRootReal, dest)?.let { error ->
            return StageResult.Failure(error)
        }
        createDirectoriesTrackingNew(parent, createdDirs)
        revalidateDestinationParent(workspaceRoot, workspaceRootReal, dest)?.let { error ->
            return StageResult.Failure(error)
        }
        // From here the parent chain is pinned by identity: every later read, move or
        // delete of the staging file proves the chain and the file are still the ones
        // judged here, so a parent swapped while the copy runs cannot redirect the
        // verification reads or the cleanup delete to a same-named foreign file.
        val pinnedParent = captureParent(workspaceRoot, parent ?: workspaceRoot)
        val tempFile = Files.createTempFile(parent, ".pipelinek-stage-", ".tmp")
        val stagingIdentity = identityOf(tempFile)
        return try {
            stagingCopier.copy(entry.descriptor.sourcePath, tempFile)
            authorityError(pinnedParent, stagingIdentity, tempFile, parent ?: workspaceRoot, dest)?.let { error ->
                deleteIfStillOurs(tempFile, stagingIdentity, pinnedParent)
                return StageResult.Failure(error)
            }
            val actualSize = Files.size(tempFile)
            if (actualSize != entry.descriptor.expectedSizeBytes) {
                deleteIfStillOurs(tempFile, stagingIdentity, pinnedParent)
                return StageResult.Failure(
                    MaterializationError.SizeMismatch(
                        source = entry.descriptor.sourcePath,
                        expectedBytes = entry.descriptor.expectedSizeBytes,
                        actualBytes = actualSize,
                    ),
                )
            }
            val actualSha = Sha256.ofFile(tempFile)
            if (actualSha != entry.descriptor.expectedSha256) {
                deleteIfStillOurs(tempFile, stagingIdentity, pinnedParent)
                return StageResult.Failure(
                    MaterializationError.ChecksumMismatch(
                        source = entry.descriptor.sourcePath,
                        expectedSha256 = entry.descriptor.expectedSha256,
                        actualSha256 = actualSha,
                    ),
                )
            }
            val execAuthorized = entry.descriptor.executable &&
                policy.executablePolicy == ExecutablePermissionPolicy.ALLOW_AUTHORIZED
            val executableApplied = applyPosixPermissions(tempFile, entry.descriptor.sourcePath, execAuthorized)
            StageResult.Success(
                StagedEntry(
                    planned = entry,
                    stagingFile = tempFile,
                    executableApplied = executableApplied,
                    parent = pinnedParent,
                    stagingIdentity = stagingIdentity,
                ),
            )
        } catch (e: IOException) {
            deleteIfStillOurs(tempFile, stagingIdentity, pinnedParent)
            StageResult.Failure(
                MaterializationError.IoFailure(
                    dest,
                    e.message ?: "I/O failure while staging '${entry.descriptor.relativeDestination}'",
                ),
            )
        }
    }

    private fun commitWithRollback(
        staged: List<StagedEntry>,
        createdDirs: List<PinnedSegment>,
        workspaceRoot: Path,
        workspaceRootReal: Path,
    ): MaterializationOutcome {
        val backups = mutableListOf<BackupEntry>()
        val committedNew = mutableListOf<CommittedEntry>()
        try {
            for (item in staged) {
                val dest = item.planned.resolvedDestination
                // Staging wrote beside the destination; the commit moves bytes to
                // it. The parent chain is judged again at this moment, so a swap
                // that landed while staging cannot receive the moved file, and a
                // link planted at the destination itself is refused rather than
                // moved aside as a backup. The pinned identity of the chain and of
                // the staging file is judged with it: the name must still lead to
                // the directory and file that staging judged.
                val revalidationError = revalidateDestinationParent(workspaceRoot, workspaceRootReal, dest)
                    ?: authorityError(
                        item.parent,
                        item.stagingIdentity,
                        item.stagingFile,
                        dest.parent ?: workspaceRoot,
                        dest,
                    )
                    ?: if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(dest)) {
                        MaterializationError.SymlinkRejected(dest, "destination")
                    } else {
                        null
                    }
                if (revalidationError != null) {
                    rollbackCommit(committedNew, backups)
                    cleanupStagingAndDirs(staged, createdDirs)
                    return MaterializationOutcome.Failed(revalidationError)
                }
                if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
                    val backup = Files.createTempFile(dest.parent, ".pipelinek-bak-", ".tmp")
                    val emptyBackupIdentity = identityOf(backup)
                    try {
                        fileMover.move(dest, backup)
                    } catch (e: IOException) {
                        runCatching { deleteIfStillOurs(backup, emptyBackupIdentity, item.parent) }
                        throw e
                    }
                    // The move replaced the empty temp name with the destination
                    // file, so the backup identity is the one the name carries now.
                    backups.add(
                        BackupEntry(
                            original = dest,
                            backup = backup,
                            parent = item.parent,
                            backupIdentity = identityOf(backup),
                        ),
                    )
                    fileMover.move(item.stagingFile, dest)
                } else {
                    fileMover.move(item.stagingFile, dest)
                    committedNew.add(CommittedEntry(path = dest, parent = item.parent, identity = identityOf(dest)))
                }
            }
        } catch (e: IOException) {
            rollbackCommit(committedNew, backups)
            cleanupStagingAndDirs(staged, createdDirs)
            return MaterializationOutcome.Failed(
                MaterializationError.IoFailure(null, e.message ?: "I/O failure during commit"),
            )
        }
        backups.forEach { runCatching { deleteIfStillOurs(it.backup, it.backupIdentity, it.parent) } }
        val result = staged.map { item ->
            MaterializedFile(
                relativeDestination = item.planned.descriptor.relativeDestination,
                resolvedPath = item.planned.resolvedDestination,
                sizeBytes = item.planned.descriptor.expectedSizeBytes,
                sha256 = item.planned.descriptor.expectedSha256,
                executable = item.executableApplied,
            )
        }
        return MaterializationOutcome.Materialized(result)
    }

    /**
     * Undoes the commit against the pinned identities: a committed file is deleted
     * and a backup is moved back only while the parent chain and the file are still
     * the ones the commit judged. A chain that no longer matches refuses the
     * operation: the foreign file behind the name stays untouched and the file this
     * materializer placed stays accounted where it lies.
     */
    private fun rollbackCommit(committedNew: List<CommittedEntry>, backups: List<BackupEntry>) {
        committedNew.asReversed().forEach { committed ->
            runCatching { deleteIfStillOurs(committed.path, committed.identity, committed.parent) }
        }
        backups.asReversed().forEach { entry ->
            runCatching {
                if (entry.parent.isIntact() &&
                    matchesIdentity(entry.backup, entry.backupIdentity) &&
                    Files.exists(entry.backup, LinkOption.NOFOLLOW_LINKS)
                ) {
                    defaultMoveFile(entry.backup, entry.original)
                }
            }
        }
    }

    private fun cleanupStagingAndDirs(staged: List<StagedEntry>, createdDirs: List<PinnedSegment>) {
        staged.forEach { entry ->
            runCatching { deleteIfStillOurs(entry.stagingFile, entry.stagingIdentity, entry.parent) }
        }
        createdDirs.asReversed().forEach { dir ->
            runCatching {
                if (matchesIdentity(dir.path, dir.identity) &&
                    Files.isDirectory(dir.path, LinkOption.NOFOLLOW_LINKS)
                ) {
                    Files.list(dir.path).use { entries ->
                        if (entries.findFirst().isEmpty) {
                            Files.deleteIfExists(dir.path)
                        }
                    }
                }
            }
        }
    }

    private fun createDirectoriesTrackingNew(dir: Path, createdDirs: MutableList<PinnedSegment>) {
        val toCreate = ArrayDeque<Path>()
        var current: Path? = dir
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            toCreate.addFirst(current)
            current = current.parent
        }
        for (missing in toCreate) {
            Files.createDirectory(missing)
            createdDirs.add(PinnedSegment(path = missing, identity = identityOf(missing)))
        }
    }

    /**
     * The typed refusal for a lost authority: a parent chain that is no longer the
     * judged chain answers `SymlinkRejected` with role `destination-parent`, and a
     * staging file that is no longer the staged file answers `IoFailure` against the
     * destination. `null` keeps the authority the caller judged.
     */
    private fun authorityError(
        parent: PinnedParent,
        fileIdentity: Any?,
        file: Path,
        parentPath: Path,
        destination: Path,
    ): MaterializationError? = when {
        !parent.isIntact() -> MaterializationError.SymlinkRejected(parentPath, "destination-parent")
        !matchesIdentity(file, fileIdentity) -> MaterializationError.IoFailure(
            destination,
            "staged file changed during materialization",
        )
        else -> null
    }

    /**
     * Deletes [file] by name only while [parent] is still the judged chain and the
     * file still carries the identity captured when this materializer created it. A
     * name that now leads elsewhere is left exactly as it is.
     */
    private fun deleteIfStillOurs(file: Path, identity: Any?, parent: PinnedParent) {
        if (parent.isIntact() && matchesIdentity(file, identity)) {
            Files.deleteIfExists(file)
        }
    }

    /**
     * Pins every existing segment of the chain from [workspaceRoot] down to [parent]
     * by the identity the filesystem reports for it, so a later swap of any segment
     * is visible even when the name still resolves.
     */
    private fun captureParent(workspaceRoot: Path, parent: Path): PinnedParent {
        val root = workspaceRoot.normalize()
        val target = parent.normalize()
        val segments = mutableListOf(PinnedSegment(root, identityOf(root)))
        if (target != root && target.startsWith(root)) {
            var current = root
            for (segment in root.relativize(target)) {
                current = current.resolve(segment)
                segments.add(PinnedSegment(current, identityOf(current)))
            }
        }
        return PinnedParent(segments)
    }

    /**
     * Whether [path] still carries [expected]. A filesystem that reports no identity
     * degrades the check to existence without following links, which still refuses a
     * swapped link but cannot tell two real directories apart.
     */
    private fun matchesIdentity(path: Path, expected: Any?): Boolean {
        if (expected == null) {
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        }
        return identityOf(path) == expected
    }

    /**
     * The filesystem identity of [path] without following links; `null` when the
     * store reports none or the path cannot be stated.
     */
    private fun identityOf(path: Path): Any? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    } catch (_: Exception) {
        null
    }

    /**
     * Judges the destination parent again, at the moment it is about to be written
     * through: every existing segment of the chain must still be a directory that
     * is not a symbolic link, and the parent's real path must still resolve inside
     * the workspace root. The preflight ran the same checks earlier; a parent
     * swapped for a link in between is invisible to it and visible here. The
     * judgement speaks for the moment it runs: it does not hold the chain against a
     * swap that lands during the write itself, so lasting authority during commit,
     * rollback and cleanup comes from the pinned identities judged alongside it.
     */
    private fun revalidateDestinationParent(
        workspaceRoot: Path,
        workspaceRootReal: Path,
        destination: Path,
    ): MaterializationError? {
        val parent = destination.parent ?: workspaceRoot
        val ancestorError = validateAncestorChain(workspaceRoot, parent)
        if (ancestorError != null) return ancestorError
        val parentReal = realPathOf(parent)
        if (WorkspacePathResolver.rejectSymlinkEscape(parentReal, workspaceRootReal) is PathResolution.Rejected) {
            return MaterializationError.SymlinkRejected(parent, "destination-escape")
        }
        return null
    }

    /**
     * Applies the POSIX mode the staged file carries into its destination, and
     * reports whether any execute bit was granted.
     *
     * Read and write bits are the intersection of the authorized base with the
     * mode the source file actually carries: `0755` when the descriptor requests
     * the execute bits and the policy authorizes them, `0644` otherwise. The
     * intersection preserves a private source mode (`0600`, `0700`) instead of
     * degrading it to the base, and no read or write permission is ever widened
     * beyond that base.
     *
     * Execute bits follow a narrower rule. Without authorization none is
     * granted. With authorization the source's own execute pattern is kept when
     * the source carries any execute bit (`0700` stays `0700`, `0711` stays
     * `0711`); when it carries none, the execute bits of the authorized base are
     * granted, because a source that arrived without them lost them in
     * transport and the descriptor recorded at capture is the authority. A
     * store without POSIX attributes keeps the base exactly as before.
     */
    private fun applyPosixPermissions(file: Path, source: Path, executableAuthorized: Boolean): Boolean {
        val view = Files.getFileAttributeView(file, PosixFileAttributeView::class.java) ?: return false
        val base = PosixFilePermissions.fromString(if (executableAuthorized) "rwxr-xr-x" else "rw-r--r--")
        val sourcePermissions = try {
            Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS)
        } catch (_: UnsupportedOperationException) {
            null
        }
        val executeBits = setOf(
            PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_EXECUTE,
        )
        val granted = if (sourcePermissions == null) {
            base
        } else {
            val readWriteBits = (base intersect sourcePermissions) - executeBits
            val grantedExecuteBits = when {
                !executableAuthorized -> emptySet<PosixFilePermission>()
                sourcePermissions.any { it in executeBits } ->
                    (base intersect sourcePermissions) intersect executeBits
                else -> base intersect executeBits
            }
            readWriteBits + grantedExecuteBits
        }
        view.setPermissions(granted)
        return granted.any { it in executeBits }
    }

    private fun linkCountOf(path: Path): Int? = try {
        (Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as? Number)?.toInt()
    } catch (_: Exception) {
        null
    }

    /**
     * Resolves the real path of a location that may not exist yet by walking up to
     * the deepest existing ancestor, resolving it through symlinks, and re-attaching
     * the remaining relative segments.
     */
    private fun realPathOf(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        val missing = ArrayDeque<Path>()
        var existing = absolute
        while (true) {
            if (Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                val resolved = try {
                    existing.toRealPath()
                } catch (_: IOException) {
                    null
                }
                if (resolved != null) {
                    var out: Path = resolved
                    for (segment in missing) {
                        out = out.resolve(segment.toString())
                    }
                    return out
                }
            }
            val name = existing.fileName ?: return absolute
            val parent = existing.parent ?: return absolute
            missing.addFirst(name)
            existing = parent
        }
    }

    /**
     * One directory of a destination parent chain with the identity captured when
     * the chain was judged; a `null` identity means the store reported none.
     */
    private data class PinnedSegment(
        val path: Path,
        val identity: Any?,
    )

    /**
     * The judged destination parent chain, root first. It stays the authority for
     * every later operation by name only while [isIntact] holds.
     */
    private data class PinnedParent(
        val segments: List<PinnedSegment>,
    )

    /**
     * Whether every pinned segment is still the directory that was judged. A
     * segment without a reported identity degrades to the no-follow directory
     * judgement, which still refuses a swapped link.
     */
    private fun PinnedParent.isIntact(): Boolean = segments.all { segment ->
        if (segment.identity == null) {
            Files.isDirectory(segment.path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(segment.path)
        } else {
            identityOf(segment.path) == segment.identity
        }
    }

    private data class StagedEntry(
        val planned: PlannedMaterializationEntry,
        val stagingFile: Path,
        val executableApplied: Boolean,
        val parent: PinnedParent,
        val stagingIdentity: Any?,
    )

    private data class BackupEntry(
        val original: Path,
        val backup: Path,
        val parent: PinnedParent,
        val backupIdentity: Any?,
    )

    private data class CommittedEntry(
        val path: Path,
        val parent: PinnedParent,
        val identity: Any?,
    )

    private sealed interface StageResult {
        data class Success(val entry: StagedEntry) : StageResult
        data class Failure(val error: MaterializationError) : StageResult
    }

    private companion object {
        private const val BUFFER_SIZE = 8192

        fun defaultCopyToStaging(source: Path, stagingFile: Path) {
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(stagingFile).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        }

        fun defaultMoveFile(source: Path, destination: Path) {
            try {
                Files.move(
                    source,
                    destination,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
