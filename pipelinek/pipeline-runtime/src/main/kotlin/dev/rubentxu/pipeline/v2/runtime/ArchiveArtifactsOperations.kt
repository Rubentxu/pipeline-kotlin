package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.runtime.capture.RetainedCaptureStore
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.artefacts.local.AntStyleGlob
import dev.rubentxu.pipeline.v2.artefacts.local.GlobSelectionLimitExceeded
import dev.rubentxu.pipeline.v2.runtime.durable.WorkspaceResolver
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.step.StepCapability
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Typed seam for `core.archiveArtifacts` (/ registry candidate)
 * The ONLY capability the registry-routed `CoreArchiveArtifactsStep.handler` consumes
 * to archive workspace files into the artifacts retention directory.
 * ## Why a typed seam
 * AGENTS.md: effectful work — I/O, files, processes — resides at named
 * ports/adapters, never embedded in a handler. Mirrors the certified pattern:
 * `WorkspaceOperations` / `WorkspaceOperationsAdapter`
 * `ShellOperations` / `ShOperationsAdapter`
 * `DeleteDirOperations` / `DeleteDirOperationsAdapter`
 * ## Scope
 * The seam intentionally hides:
 * - canonical [dev.rubentxu.pipeline.v2.runtime.durable.WorkspaceResolver] —
 *   stage workspace and artefacts-directory resolution (adapter-owned);
 * - filesystem primitives — the adapter is the only place that calls
 *   `Files.copy` / `Files.createDirectories` / sha256;
 * - the event sink — the adapter is the ONLY emitter of `ArtifactArchived` /
 *   `ArtifactArchiveFailed`;
 * - run identity and stage identity — bound by the adapter from the runtime context.
 * ## Failure semantics
 * Implementations return [ArchiveArtifactsResult] (closed typed ADT). Re-classification
 * to [dev.rubentxu.pipeline.v2.domain.StepOutcome] is the responsibility of the handler,
 * which maps `Failed` to the typed failure output (never an exception: a thrown handler
 * is classified ENGINE by the boundary, while archive failures are legacy SCRIPT).
*/
interface ArchiveArtifactsOperations {

    /**
     * Archives workspace files matching the Ant-style [ArchiveArtifactsInput.artifacts]
     * pattern into the run's artefacts retention directory.
     * Each capture's minted identity travels with it into the public channels the
     * adapter feeds — the durable event entry, and, through the step, the wire output
     * and the recorded handle — so a consumer outside the runtime can tell two captures
     * of one visible name apart without ever touching the private retention layout.
     * When the request carries [ArchiveArtifactsInput.captureLimits], this operation is
     * the owner of that budget: it consumes the ceiling over the files it selects and
     * over the bytes it really retains, refuses a set that does not fit, and takes back
     * what it retained when the capture fails.
*/
    fun archive(input: ArchiveArtifactsInput): ArchiveArtifactsResult

    /**
     * Reads back the captured bytes one [CaptureReceipt] names, from the write-once
     * digest address the retention tree holds them at.
     *
     * The answer is about THE CAPTURE, never about the workspace: the bytes returned
     * are the ones the receipt was minted from, read from the digest address no later
     * capture rewrites — so a consumer that parses what this returns publishes facts
     * about exactly the bytes the receipt's digest names, whatever the workspace does
     * after the capture. The read is ONE authorized opening of the address: the node
     * is opened without following a final-symbolic link, its size is taken from that
     * open, and exactly that many bytes are consumed through the same opening — so
     * the bytes verified are byte-for-byte the bytes delivered, and no swap of the
     * node between a check and a read can put either outside the authorized roots.
     * The read is capped at [MAX_READ_BACK_BYTES] bytes and at the receipt's own
     * size: an address that holds more bytes than the receipt names, fewer than it
     * names, or a receipt naming more than the cap, is refused rather than read.
     * A read that cannot honour the receipt — an address that holds nothing, a
     * non-regular node, bytes that diverge from the receipt's identity — is a typed
     * [CapturedBytesRefusal], never bytes under suspicion. A file store that cannot
     * open without following links answers with a refusal, never with bytes that may
     * have travelled through a link.
     */
    fun openCapture(receipt: CaptureReceipt): CapturedBytesResult

    companion object {
        /**
         * The explicit byte ceiling of one [openCapture] read-back.
         *
         * The read-back holds the whole capture in memory, so the contract states the
         * largest receipt it will answer for instead of letting the machine decide by
         * exhausting itself. A capture beyond this size stays stored and true at its
         * digest address; it is simply not handed out in one read.
         */
        const val MAX_READ_BACK_BYTES: Long = 1_073_741_824L
    }
}

/** The captured bytes, read back verified from the digest address the receipt names. */
class CapturedBytes(val bytes: ByteArray) : CapturedBytesResult

/**
 * The typed refusal to hand out bytes the receipt cannot vouch for.
 *
 * The message names the receipt whose read failed and the fact that failed — the
 * address, the node shape, the size or the digest — so the consumer's refusal carries
 * a truthful diagnostic instead of a suspicion.
 */
class CapturedBytesRefusal(val message: String) : CapturedBytesResult

/** The closed answer of a verified read-back of a capture. */
sealed interface CapturedBytesResult

/** Successful archive outcome with deterministic per-file receipts (no timestamps). */
data class ArchiveArtifactsSuccess(
    val files: List<CaptureReceipt>,
) : ArchiveArtifactsResult

/** Typed archive failure carrying the legacy `FailureKind` (SCRIPT) and message. */
data class ArchiveArtifactsFailed(
    val failureKind: FailureKind,
    val message: String,
) : ArchiveArtifactsResult

sealed interface ArchiveArtifactsResult

/**
 * The verified local capture of one archived file.
 *
 * Three identities, never interchangeable:
 * - [captureId] identifies THE CAPTURE — an identity minted per capture event, equal to
 *   no other capture's, independent of the captured name, path and bytes.
 * - [blobId] identifies THE BYTES — the canonical digest whose write-once address the
 *   retention tree holds them at.
 * - [name] is the visible name the capture was taken under — a description, not an
 *   identity; several captures may share one, so no consumer may resolve a capture by
 *   it alone.
 *
 * The digest and the size are read back FROM the stored target — never supplied by the
 * producer — and the pair is what the durable `ArtifactArchived` event declares: a receipt
 * never describes bytes other than the ones the retention directory held at capture time.
 * The bytes a receipt names live at a digest-addressed, write-once location the archive
 * adapter never rewrites, so a later capture under the same visible name cannot mutate
 * them: a receipt stays true about retrievable bytes for as long as the retention tree
 * holds, and two receipts under one visible name always resolve to their own digest
 * addresses.
 *
 * The run and stage bind the receipt to the context that produced it and it deliberately
 * holds no physical path: the retention location is resolved by [WorkspaceResolver] at
 * read time, so the receipt survives a relocated control root. The seam binds a run and a
 * stage and nothing finer, so step and attempt identity are explicitly absent — the event
 * emission is what pairs this receipt with its place in the run's history.
 */
data class CaptureReceipt(
    val captureId: ArtifactId,
    val runId: String,
    val stageName: String,
    val name: ArtifactName,
    val blobId: BlobId,
    val size: Long,
) {
    init {
        require(runId.isNotBlank()) { "CaptureReceipt requires the run identity that produced the capture" }
        require(stageName.isNotBlank()) { "CaptureReceipt requires the stage identity that produced the capture" }
        require(size >= 0L) { "CaptureReceipt size must be non-negative, got $size" }
    }
}

val ARTIFACT_ARCHIVE_OPERATIONS_CAPABILITY: StepCapability =
    StepCapability("artifact-archive.operations")

/**
 * The first path segment the archive adapter reserves for its digest-addressed
 * capture zone. A workspace file whose visible name would land inside it cannot be
 * archived without occupying an address the receipts name, so such a capture is a
 * typed refusal, never a write.
 */
private const val BLOB_ZONE = "_blobs"

/** The chunk one bounded copy moves per read while it charges the budget. */
private const val COPY_BUFFER_BYTES = 8 * 1024

/**
 * The typed refusal of a capture the retention store cannot honour (escape of the
 * workspace or the retention root, a visible name that falls inside the reserved
 * digest-addressed zone, a special node where the capture needs a regular
 * file, bytes that do not match their source).
 *
 * It remains an [IllegalStateException] on purpose: [ArchiveArtifactsOperationsAdapter.archive]
 * catches every exception at its boundary and re-emits the refusal as the typed
 * [ArchiveArtifactsFailed] result, so naming the failure changes what a reader of the
 * throw site sees without changing what the handler sees.
 */
internal class ArchiveCaptureRefusal(message: String) : IllegalStateException(message)

/**
 * The refusal of a capture the publication's own budget does not cover.
 *
 * It is a different refusal from [ArchiveCaptureRefusal]: the store could have honoured
 * the capture, and the publication's declared ceiling says it must not be retained. The
 * archive boundary answers it as [FailureKind.USER] — the same kind the publication
 * itself refuses a ceiling with — so a set that does not fit is never reported as a
 * broken script.
 */
internal class ArchiveBudgetRefusal(message: String) : IllegalStateException(message)

/**
 * What a failed capture could not take back, attached to the failure that stopped it.
 *
 * It is never thrown: the discard of a failed capture attaches it as a suppressed entry
 * to the failure the capture already carries, so the boundary that reports the failure
 * can name the residue without replacing the cause that stopped the capture.
 */
internal class ArchiveResiduePending(val residue: List<Path>) : Exception(
    "could not take back ${residue.size} retained path(s): ${residue.joinToString()}",
)

/**
 * The bytes one bounded copy retained, and their digest.
 *
 * The digest is computed over the exact bytes the copy wrote — never over a second read
 * of the source — so the receipt minted from it names the retained bytes by construction.
 */
internal data class BoundedCopy(val size: Long, val sha256: String)

/**
 * The budget one verified capture may retain while it copies.
 *
 * The three ceilings travel together because the copy charges them together, chunk by
 * chunk: [fileCap] caps this file, [totalMax] names the ceiling the message reports and
 * [totalRemaining] caps what this file may still spend of it.
 */
private data class CaptureBudget(val fileCap: Long, val totalMax: Long, val totalRemaining: Long)

/**
 * Names what a failed capture left behind, after the cause that stopped it.
 *
 * The primary message stays first and untouched: a cleanup that failed never replaces
 * the failure it followed. Each entry the discard attached names one leftover — retained
 * paths the store could not take back, or a cleanup step that failed — so the event and
 * the typed message carry the residue instead of dropping it where only a debugger
 * would find it.
 */
internal fun cleanupAppendix(failure: Throwable): String {
    if (failure.suppressed.isEmpty()) return ""
    val notes = failure.suppressed.map { suppressed ->
        val pending = suppressed as? ArchiveResiduePending
        if (pending != null) {
            "could not take back ${pending.residue.size} retained path(s): " +
                pending.residue.joinToString()
        } else {
            "cleanup failed: ${suppressed.message ?: suppressed.javaClass.simpleName}"
        }
    }
    return " (${notes.joinToString("; ")})"
}

/**
 * The budget a publication hands to the operation that copies its files.
 *
 * The copy is the owner of the budget: it decides what it selects and what it retains,
 * so it is the operation that must consume the ceiling — over the files it selects and
 * over the bytes it REALLY retains, never over what a selection measured before the
 * read. A source that changes between the selection and the read is therefore charged
 * for what the store holds afterwards, not for what it looked like before.
 *
 * The numbers are the publication's own declaration: they are ceilings, never a widening,
 * and the copy refuses rather than raising them.
 */
data class ArchiveCaptureLimits(
    /** The most files one capture may retain. */
    val maxFiles: Int,
    /** The most bytes one capture may retain in total. */
    val maxTotalBytes: Long,
    /** The most bytes one single file of the capture may retain. */
    val maxFileBytes: Long,
) {
    init {
        require(maxFiles >= 0) { "ArchiveCaptureLimits maxFiles must not be negative, got $maxFiles" }
        require(maxTotalBytes >= 0L) {
            "ArchiveCaptureLimits maxTotalBytes must not be negative, got $maxTotalBytes"
        }
        require(maxFileBytes >= 0L) {
            "ArchiveCaptureLimits maxFileBytes must not be negative, got $maxFileBytes"
        }
    }
}

/**
 * Canonical input payload of `core.archiveArtifacts` (typed contract)
 * Jenkins-verbatim signature `archiveArtifacts(artifacts, allowEmptyArchive=false,
 * excludes="", fingerprint=false)`. `fingerprint` is carried on the wire for envelope
 * parity but the handler does not act on it (deferral).
*/
data class ArchiveArtifactsInput(
    val artifacts: String,
    val allowEmptyArchive: Boolean = false,
    val excludes: String = "",
    val fingerprint: Boolean = false,
    /**
     * Optional logical name attached to this archive (.ecosystem-local-first)
     * When non-null AND non-blank, the archive's files are recorded in the
     * `ArtifactIndexCapability` under this name, and a subsequent
     * `core.artifact.query(name = ...)` call can retrieve the handle.
     * When null (the default), the archive behaves exactly as before the
     * Files are copied to the retention directory, no index
     * entry is recorded, the legacy byte-shape is preserved.
     * Backward-compatibility:
     *  - The codec includes `name` only when non-null.
     *  - The handler ignores null `name` (no index interaction).
     *  - Existing tests that construct `ArchiveArtifactsInput(artifacts, ...)`
     *    continue to compile and behave the same.
*/
    val name: String? = null,
    val publicationClassification: String,
    /**
     * The budget the publication that owns this capture hands to the copy, or null when
     * the capture declares none — the legacy archive path keeps the limits it always had.
     *
     * The budget travels with the request because the copy is its owner: the operation
     * that retains the bytes is the one that consumes the ceiling.
     */
    val captureLimits: ArchiveCaptureLimits? = null,
) {
    /** Preserves the historical archive input and its default-argument constructor. */
    constructor(
        artifacts: String,
        allowEmptyArchive: Boolean = false,
        excludes: String = "",
        fingerprint: Boolean = false,
        name: String? = null,
    ) : this(artifacts, allowEmptyArchive, excludes, fingerprint, name, "artifact")

    /** Preserves the historical copy while retaining this input's classification. */
    fun copy(artifacts: String, allowEmptyArchive: Boolean, excludes: String, fingerprint: Boolean, name: String?):
        ArchiveArtifactsInput = copy(artifacts, allowEmptyArchive, excludes, fingerprint, name, publicationClassification)

    companion object {
        /** Retains the default-argument bridge for callers compiled against the earlier input. */
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun `copy$default`(
            input: ArchiveArtifactsInput, artifacts: String?, allowEmptyArchive: Boolean, excludes: String?,
            fingerprint: Boolean, name: String?, mask: Int, marker: Any?,
        ): ArchiveArtifactsInput = input.copy(
            if (mask and 1 != 0) input.artifacts else requireNotNull(artifacts),
            if (mask and 2 != 0) input.allowEmptyArchive else allowEmptyArchive,
            if (mask and 4 != 0) input.excludes else requireNotNull(excludes),
            if (mask and 8 != 0) input.fingerprint else fingerprint,
            if (mask and 16 != 0) input.name else name,
        )
    }

    init {
        require(artifacts.isNotBlank()) { "core.archiveArtifacts requires a non-blank artifacts pattern" }
        if (name != null) {
            require(name.isNotBlank()) {
                "core.archiveArtifacts 'name' must be null or non-blank (got blank)"
            }
            require('\n' !in name && '\r' !in name) {
                "core.archiveArtifacts 'name' must not contain newlines"
            }
        }
    }
}

/**
 * Production adapter for [ArchiveArtifactsOperations]
 * Reuses the certified `AntStyleGlob` substrate (pipeline-artefacts-local) for pattern
 * matching and the canonical [WorkspaceResolver] for stage-workspace and artefacts
 * retention-directory resolution — mirroring the legacy retention layout
 * `<controlDirRoot>/artifacts/<runId>/<stageName>/`.
 * Legacy-parity semantics preserved verbatim:
 * - empty match + `allowEmptyArchive=false` → `ArtifactArchiveFailed` + typed failure;
 * - empty match + `allowEmptyArchive=true` → success with an EMPTY `ArtifactArchived`
 *   event (legacy emits the event with zero entries);
 * - per-file copy failure → `ArtifactArchiveFailed` + typed failure, no partial success.
 * When the request carries a publication budget, this adapter is its owner: the selection
 * it makes is bounded by the budget, the bytes it retains are charged against it as the
 * store holds them, a set that does not fit is refused as the publication's own ceiling
 * (USER), and a capture that fails takes back the visible copies it wrote and the digest
 * addresses it occupied — so nothing of a refused capture survives as a publication that
 * looks like a success.
 * The glob translation delegates to `AntStyleGlob` (the certified Ant engine) and
 * applies `excludes` after the Jenkins
 * 13-entry default excludes. Each matched file is a verified capture: the source is read
 * once, into a staging copy that consumes the budget while it lands and digests the
 * exact bytes it retains; identical stored bytes are kept without reopening them, and a
 * changed target is re-copied with the receipt minted only from the values read back from
 * the store afterwards. Every capture also secures its bytes under a digest-addressed,
 * write-once location inside the retention tree —
 * `<artefacts>/<runId>/<stage>/[BLOB_ZONE]/<sha256>` — and the receipt is read back from
 * THAT copy: a later capture under the same visible name lands on its own digest address,
 * so the bytes an emitted receipt names stay retrievable and untouched no matter what the
 * run archives afterwards. The staged copy of an address nobody holds is measured against
 * the digest and size that address names BEFORE it moves into place, so no race with a
 * rewritten source can occupy a digest address with bytes it does not name. A capture
 * whose stored bytes do not match its source — or whose
 * bytes would reach the store through a symbolic link leaving the workspace or the
 * retention root — is a typed failure with no success event, never a partial success.
 * The class is `open` for one reason: [readStoredBytesOnce] is the seam that owns the
 * single authorized opening of a digest address, and a test subclass must be able to act
 * inside the window that seam closes to exercise the swap law deterministically.
*/
open class ArchiveArtifactsOperationsAdapter(
    private val runIdString: String,
    private val stageIdentity: StageIdentity,
    private val controlDirRoot: Path,
    private val eventSink: dev.rubentxu.pipeline.v2.events.EventSink,
    /** Optional project-workspace override (--workspace). */
    private val workspaceBase: Path? = null,
    /**
     * The shared execution location. `null` keeps the previous
     * reconstruction for direct construction; the bridge always supplies it and
     * retiring the fallback is.
*/
    private val executionLocation: dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation? = null,
    private val operationId: String?,
) : ArchiveArtifactsOperations {
    /** Preserves the constructor and defaults used by existing archive clients. */
    constructor(
        runIdString: String,
        stageIdentity: StageIdentity,
        controlDirRoot: Path,
        eventSink: dev.rubentxu.pipeline.v2.events.EventSink,
        workspaceBase: Path? = null,
        executionLocation: dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation? = null,
    ) : this(runIdString, stageIdentity, controlDirRoot, eventSink, workspaceBase, executionLocation, null)


    /**
     * The directory the user pattern is resolved against.
     * The archive source is a user path, so it anchors on
     * CURRENT_DIRECTORY and a `dir(...)` scope moves it. With no scope this is
     * the stage workspace — what the private resolver returned — so behaviour at
     * the root is unchanged.
     * The durable store stays under `controlDirRoot/artefacts/...`; it is an
     * INTERNAL_STORE path and is never a workspace anchor.
*/
    private fun sourceRoot(resolver: WorkspaceResolver): Path {
        val shared = executionLocation?.cwd
        if (shared != null) {
            Files.createDirectories(shared)
            return shared
        }
        return resolver.ensureCreated(resolver.resolve(stageIdentity.name, stageIdentity.index))
    }

    override fun archive(input: ArchiveArtifactsInput): ArchiveArtifactsResult {
        val resolver = WorkspaceResolver(controlDirRoot, workspaceBase)
        val workspace = sourceRoot(resolver)
        val limits = input.captureLimits

        val matched: List<Path> = try {
            // The copy owns the budget: when the publication declares one, the selection
            // this copy makes is bounded by it — a tree that grew past the ceiling is
            // refused here, before a single byte is retained.
            if (limits == null) {
                AntStyleGlob(input.artifacts).match(
                    root = workspace,
                    // The list-in-a-String convention is read by the glob, which knows that a comma
                    // inside `{...}` belongs to the pattern and is not a separator. This adapter used
                    // to carry its own copy of that split, and it shredded Ant alternation.
                    excludes = AntStyleGlob.splitPatternList(input.excludes),
                    defaultExcludes = true,
                )
            } else {
                AntStyleGlob(input.artifacts).matchBounded(
                    root = workspace,
                    excludes = AntStyleGlob.splitPatternList(input.excludes),
                    defaultExcludes = true,
                    maxFiles = limits.maxFiles,
                )
            }
        } catch (e: GlobSelectionLimitExceeded) {
            val reason = "The selection for '${input.artifacts}' holds more than the ceiling of " +
                "${e.maxFiles} files per capture; refusing to retain it"
            eventSink.append(archiveFailedEvent(reason))
            return ArchiveArtifactsFailed(
                failureKind = FailureKind.USER,
                message = "archiveArtifacts: $reason",
            )
        } catch (e: Exception) {
            val reason = "Glob pattern '${input.artifacts}' failed: ${e.message}"
            eventSink.append(archiveFailedEvent(reason))
            return ArchiveArtifactsFailed(
                failureKind = FailureKind.SCRIPT,
                message = "archiveArtifacts glob failed: ${e.message}",
            )
        }

        if (matched.isEmpty() && !input.allowEmptyArchive) {
            val reason = "No files matched glob pattern '${input.artifacts}' and allowEmptyArchive is false"
            eventSink.append(archiveFailedEvent(reason))
            return ArchiveArtifactsFailed(
                failureKind = FailureKind.SCRIPT,
                message = "archiveArtifacts: no files matched '${input.artifacts}'",
            )
        }

        return try {
            val entries = captureAll(workspace, matched, resolver, limits)
            val publicationId = java.util.UUID.randomUUID().toString()
            eventSink.append(
                dev.rubentxu.pipeline.v2.events.ArtifactArchived(
                    eventId = publicationId,
                    runId = runIdString,
                    sequence = 0L,
                    occurredAt = java.time.Instant.now(),
                    files = entries.map {
                        dev.rubentxu.pipeline.v2.events.ArtifactEntry(
                            runId = it.runId,
                            stageName = it.stageName,
                            relPath = it.name.value,
                            sha256 = it.blobId.value,
                            size = it.size,
                            archivedAt = java.time.Instant.now(),
                            captureId = it.captureId.value,
                        )
                    },
                    publication = dev.rubentxu.pipeline.v2.events.ArtifactPublication(
                        version = 1,
                        publicationId = publicationId,
                        operationId = operationId,
                        classification = input.publicationClassification,
                    ),
                ),
            )
            ArchiveArtifactsSuccess(files = entries.toList())
        } catch (e: ArchiveBudgetRefusal) {
            // The publication's own ceiling: the set does not fit, so it is not retained
            // and the refusal keeps the reason the copy refused it for. What the failed
            // capture could not take back travels after the cause, never instead of it.
            val reason = "Failed to archive: ${e.message}${cleanupAppendix(e)}"
            eventSink.append(archiveFailedEvent(reason))
            ArchiveArtifactsFailed(
                failureKind = FailureKind.USER,
                message = "archiveArtifacts: ${e.message}${cleanupAppendix(e)}",
            )
        } catch (e: Exception) {
            val reason = "Failed to archive: ${e.message}${cleanupAppendix(e)}"
            eventSink.append(archiveFailedEvent(reason))
            ArchiveArtifactsFailed(
                failureKind = FailureKind.SCRIPT,
                message = "archiveArtifacts: failed to archive: ${e.message}",
            )
        }
    }

    /**
     * Captures every file of [matched] — files under [workspace] — into the retention tree
     * and returns one verified receipt per file, in order.
     *
     * Each capture is written to the digest-addressed zone and recorded by identity, so the
     * receipts are readable through the retained-capture store alone. The visible copy of a
     * file lands at its path relative to [workspace] under the stage directory of this
     * adapter's stage identity. Throws [ArchiveCaptureRefusal] (or an I/O failure) on the
     * first file the store cannot honour.
     *
     * [limits], when the publication declares a budget, is consumed HERE — over the files
     * this capture selects and over the bytes it really retains. The bytes are charged
     * with what the store holds afterwards, so a source that changes between the selection
     * and the read is charged for what was retained, not for what it looked like before.
     *
     * A capture that fails takes back what it retained: the visible copies it wrote and
     * the digest addresses it occupied are removed, and the identity records are written
     * only once the whole set is retained — so a failed capture leaves no capture behind
     * that a consumer could read as an archived one. A digest address another capture
     * adopted in the meantime is not taken back: it answers for bytes a recorded receipt
     * names. What could not be taken back travels with the failure as its suppressed
     * entries, after the cause that stopped the capture.
     */
    internal fun captureAll(
        workspace: Path,
        matched: List<Path>,
        resolver: WorkspaceResolver = WorkspaceResolver(controlDirRoot, workspaceBase),
        limits: ArchiveCaptureLimits? = null,
    ): List<CaptureReceipt> {
        val artifactDir = resolver.resolveArchiveDir(runIdString, stageIdentity.name)
        val blobDir = artifactDir.resolve(BLOB_ZONE)
        val entries = mutableListOf<CaptureReceipt>()
        val workspaceReal = workspace.toRealPath()
        // The containment base is the retention root, not the stage directory: a link
        // planted at or above the stage directory makes that directory's own real path
        // leave the store, so a base taken from it would approve the escape it must
        // refuse. `resolveArchiveDir` fixes the lexical shape
        // `<controlDirRoot>/artefacts/<runId>/<stage>`: two levels up is the root.
        val retentionRoot = Files.createDirectories(artifactDir.parent!!.parent).toRealPath()
        // Only what this attempt created is this attempt's to remove; a digest address
        // another capture adopted in the meantime stays, even when this attempt occupied
        // it first — the store's records say who adopted it.
        val retained = RetainedArtefacts(isAdopted = { blob ->
            RetainedCaptureStore(controlDirRoot).isReferenced(blobDir, blob.fileName.toString())
        })
        try {
            var retainedBytes = 0L
            for (file in matched) {
                val relativePath = workspace.relativize(file)
                if (relativePath.nameCount == 0 || relativePath.isAbsolute || relativePath.startsWith("..")) {
                    throw ArchiveCaptureRefusal("archived path '$relativePath' escapes the workspace root")
                }
                if (relativePath.getName(0).toString() == BLOB_ZONE) {
                    throw ArchiveCaptureRefusal(
                        "archived path '$relativePath' names the reserved digest-addressed zone '$BLOB_ZONE/'",
                    )
                }
                // The walk bounded the NAME to the workspace, but a leaf symlink carries the
                // BYTES from wherever it points: the resolved source must live inside the
                // workspace root before any of its bytes are stored.
                if (!file.toRealPath().startsWith(workspaceReal)) {
                    throw ArchiveCaptureRefusal("archive source '$file' resolves outside the workspace root")
                }
                // The budget is charged BEFORE the copy when the source already shows the
                // size it will retain: a set that cannot fit is refused without retaining
                // a byte of it.
                if (limits != null) {
                    val sourceSize = Files.size(file)
                    if (sourceSize > limits.maxFileBytes) {
                        throw ArchiveBudgetRefusal(
                            "'$relativePath' is $sourceSize bytes, over the ceiling of ${limits.maxFileBytes} " +
                                "per file; refusing to retain it",
                        )
                    }
                    if (sourceSize > limits.maxTotalBytes - retainedBytes) {
                        throw ArchiveBudgetRefusal(
                            "retaining '$relativePath' would take the capture over the ceiling of " +
                                "${limits.maxTotalBytes} bytes; refusing to retain it",
                        )
                    }
                }
                val targetDir = artifactDir.resolve(relativePath.parent ?: Path.of(""))
                Files.createDirectories(targetDir)
                requireStoredInsideRetention(targetDir, retentionRoot)
                val target = targetDir.resolve(relativePath.fileName)
                // The copy consumes the budget WHILE it retains: the per-file balance caps
                // this file, the remaining total caps the whole capture. Enforcement happens
                // inside the copy, so a source that grows past the ceiling mid-read is refused
                // at the crossing byte instead of after the store already holds it.
                val budget = CaptureBudget(
                    fileCap = limits?.maxFileBytes ?: Long.MAX_VALUE,
                    totalMax = limits?.maxTotalBytes ?: Long.MAX_VALUE,
                    totalRemaining = if (limits == null) Long.MAX_VALUE else limits.maxTotalBytes - retainedBytes,
                )
                val receipt = captureVerified(
                    file,
                    target,
                    blobDir,
                    relativePath.toString(),
                    retentionRoot,
                    retained,
                    budget,
                )
                // What the budget is charged with are the bytes the store holds, read back
                // from the digest address the receipt names.
                retainedBytes += receipt.size
                entries.add(receipt)
            }
            // The record is what lets a consumer holding only the control root and the
            // capture identity read these bytes back; a capture it cannot resolve is
            // not reported as archived. The records are written once the whole set is
            // retained, so a capture that fails leaves no identity naming bytes that
            // are not there.
            for (entry in entries) {
                requireStoredInsideRetention(blobDir, retentionRoot)
                RetainedCaptureStore(controlDirRoot).record(
                    blobDir = blobDir,
                    captureId = entry.captureId.value,
                    runId = entry.runId,
                    stageName = entry.stageName,
                    name = entry.name.value,
                    sha256 = entry.blobId.value,
                    size = entry.size,
                )
            }
            return entries
        } catch (failure: Exception) {
            retained.discard(failure)
            throw failure
        }
    }

    /**
     * What one capture attempt put in the retention tree, so a failed capture can take it
     * back.
     *
     * Only what the attempt CREATED is registered: a visible copy it wrote and a digest
     * address it occupied. Bytes another capture had already stored stay — they belong to
     * the receipts that name them, and a failed capture hands no receipt out. A visible
     * copy another capture has since rewritten is left alone too: it is no longer this
     * attempt's copy.
     */
    internal class RetainedArtefacts(private val isAdopted: (Path) -> Boolean = { false }) {
        private val written = mutableListOf<VisibleCopy>()
        private val occupied = mutableListOf<Path>()

        /** The visible copy this attempt wrote at [path], holding the bytes of [sha256]. */
        fun visibleWritten(path: Path, sha256: String) {
            written.add(VisibleCopy(path, sha256))
        }

        /** The digest address this attempt occupied at [path]. */
        fun addressOccupied(path: Path) {
            occupied.add(path)
        }

        /**
         * Removes what this attempt retained and returns the paths it could not take back.
         *
         * A cleanup that fails is attached to [cause] instead of replacing it: the failure
         * that stopped the capture stays the one the caller reads, and the leftovers travel
         * as its suppressed entries. A visible copy another capture has since rewritten is
         * left alone — it is no longer this attempt's copy — and a digest address another
         * capture adopted is left alone too: identical bytes shared by construction stay
         * readable under the receipt that adopted them.
         */
        fun discard(cause: Throwable): List<Path> {
            val residue = mutableListOf<Path>()
            for (entry in written) {
                if (entry.stillHolds() && !delete(entry.path, cause)) {
                    residue.add(entry.path)
                }
            }
            for (path in occupied) {
                if (isAdopted(path)) continue
                if (!delete(path, cause)) {
                    residue.add(path)
                }
            }
            if (residue.isNotEmpty()) {
                cause.addSuppressed(ArchiveResiduePending(residue.toList()))
            }
            return residue.toList()
        }

        private fun delete(path: Path, cause: Throwable): Boolean {
            return try {
                Files.deleteIfExists(path)
                true
            } catch (cleanupFailure: Exception) {
                cause.addSuppressed(cleanupFailure)
                false
            }
        }

        /** A visible copy this attempt wrote, and the bytes it wrote there. */
        private class VisibleCopy(val path: Path, private val sha256: String) {
            /** Whether the copy still holds the bytes this attempt wrote there. */
            fun stillHolds(): Boolean = try {
                Files.isRegularFile(path) && Sha256.ofFile(path) == sha256
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun archiveFailedEvent(reason: String): dev.rubentxu.pipeline.v2.events.ArtifactArchiveFailed =
        dev.rubentxu.pipeline.v2.events.ArtifactArchiveFailed(
            eventId = java.util.UUID.randomUUID().toString(),
            runId = runIdString,
            sequence = 0L,
            occurredAt = java.time.Instant.now(),
            reason = reason,
        )

    /**
     * Captures one file and returns the receipt of what the store holds afterwards.
     *
     * The source is read ONCE, into a staging copy inside the digest zone: that copy
     * consumes the publication's budget ([CaptureBudget.fileCap] per file,
     * [CaptureBudget.totalRemaining] for the whole capture) as it lands and digests
     * the exact bytes it retains, so a source
     * that grows between the selection and the read is charged for the retained bytes
     * and refused at the crossing byte — before out-of-budget bytes are retained
     * anywhere. The visible name keeps the legacy semantics — the latest capture's
     * bytes, idempotently kept when identical — and the receipt is minted ONLY from
     * values read back from the digest address: the bytes a receipt names live at a
     * location no later capture rewrites, so a receipt stays true about retrievable
     * bytes no matter what the run archives under the same visible name afterwards. A
     * copy whose bytes never match what the store must hold — staging, visible copy or
     * digest address — is a refused capture, never a receipt that lies.
     */
    private fun captureVerified(
        source: Path,
        target: Path,
        blobDir: Path,
        relativePath: String,
        retentionRoot: Path,
        retained: RetainedArtefacts,
        budget: CaptureBudget,
    ): CaptureReceipt {
        Files.createDirectories(blobDir)
        // The zone the digests name must itself live inside the retention tree: a link
        // planted at the zone's position would otherwise stage bytes outside it.
        requireStoredInsideRetention(blobDir, retentionRoot)
        // The single read of the source: the staging copy consumes the budget while it
        // lands and digests the exact bytes it retains.
        val staging = Files.createTempFile(blobDir, ".capture-", ".tmp")
        val staged: BoundedCopy
        try {
            staged = copyBounded(
                source,
                staging,
                budget.fileCap,
                budget.totalMax,
                budget.totalRemaining,
                relativePath,
            )
        } catch (failure: Exception) {
            takeBack(staging, failure)
            throw failure
        }
        try {
            captureVisible(staging, staged, target, relativePath, retentionRoot, retained)
            val blob = secureStagedBlob(staging, staged, blobDir, relativePath, retained)
            // The temp served its purpose in every path: our move placed the bytes, or
            // the address already held them. It never becomes the receipt's bytes.
            Files.deleteIfExists(staging)
            return mintReceiptFromStore(blob, staged, relativePath)
        } catch (failure: Exception) {
            takeBack(staging, failure)
            throw failure
        }
    }

    /**
     * Copies [source] to [dest], consuming the publication's budget while it retains.
     *
     * The per-file balance ([fileCap]) and the remaining total ([totalMax] with
     * [totalRemaining] still unspent) are charged chunk by chunk, BEFORE each chunk
     * lands: the byte that would cross a ceiling is never retained, and the partial
     * copy is removed before the refusal leaves. The digest covers exactly the bytes
     * written, so a receipt minted from the returned identity names the retained bytes
     * by construction.
     */
    internal fun copyBounded(
        source: Path,
        dest: Path,
        fileCap: Long,
        totalMax: Long,
        totalRemaining: Long,
        relativePath: String,
    ): BoundedCopy {
        try {
            Files.newInputStream(source).use { input ->
                return copyStreamBounded(input, dest, fileCap, totalMax, totalRemaining, relativePath)
            }
        } catch (failure: Exception) {
            takeBack(dest, failure)
            throw failure
        }
    }

    /**
     * The loop [copyBounded] charges per chunk, fed by any stream.
     *
     * The seam exists so the law it closes needs no race to be exercised: a stream that
     * keeps yielding past the ceiling — what a source grown mid-read looks like to the
     * copy — is refused at the crossing byte here, deterministically, with small data.
     * A refusal removes the partial [dest] before it leaves, so out-of-budget bytes are
     * never retained anywhere.
     */
    internal fun copyStreamBounded(
        input: java.io.InputStream,
        dest: Path,
        fileCap: Long,
        totalMax: Long,
        totalRemaining: Long,
        relativePath: String,
    ): BoundedCopy {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        try {
            Files.newOutputStream(
                dest,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { output ->
                val chunk = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    if (count + read > fileCap) {
                        throw ArchiveBudgetRefusal(
                            "copying '$relativePath' reads past the ceiling of $fileCap bytes " +
                                "per file; refusing to retain it",
                        )
                    }
                    if (count + read > totalRemaining) {
                        throw ArchiveBudgetRefusal(
                            "copying '$relativePath' would take the capture past the ceiling of " +
                                "$totalMax bytes; refusing to retain it",
                        )
                    }
                    output.write(chunk, 0, read)
                    digest.update(chunk, 0, read)
                    count += read
                }
            }
        } catch (failure: Exception) {
            takeBack(dest, failure)
            throw failure
        }
        return BoundedCopy(size = count, sha256 = Sha256.finish(digest))
    }

    /**
     * Copies the staged bytes to their digest address, write-once.
     *
     * The address `<blobDir>/<sha256>` is an identity of content, never a mutable
     * position: a file already holding that address is left untouched (two captures of
     * the same content share one address by construction), and only an address nobody
     * holds yet is created — by moving the measured staging copy atomically. The move
     * is what occupies the address: only the attempt whose move placed the bytes
     * registers them as its own, so a capture that fails later takes back only what it
     * retained. An address another capture adopted, or won concurrently, is never this
     * attempt's to remove. A non-regular node planted at the address is refused, not
     * written through.
     */
    private fun secureStagedBlob(
        staging: Path,
        staged: BoundedCopy,
        blobDir: Path,
        relativePath: String,
        retained: RetainedArtefacts,
    ): Path {
        val blob = blobDir.resolve(staged.sha256)
        if (Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) {
            if (!readAttributesNoFollow(blob).isRegularFile) {
                throw ArchiveCaptureRefusal(
                    "digest address for '$relativePath' is not a regular stored file: refusing to write through it",
                )
            }
            return blob
        }
        val occupied = try {
            Files.move(staging, blob, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: FileAlreadyExistsException) {
            // A concurrent capture of the same content reached the address first: the
            // digest IS the identity, and every write to an address moves a staging copy
            // measured by the copy above, so the address names the same bytes this
            // capture retained.
            Files.deleteIfExists(staging)
            false
        }
        // The address is this attempt's from the moment its own move occupied it: a
        // capture that fails later must not leave bytes behind under a name no receipt
        // holds.
        if (occupied) {
            retained.addressOccupied(blob)
        }
        return blob
    }

    /**
     * Reads the digest address back and mints the receipt from what the store holds.
     *
     * The size is read before any content: only an address holding exactly the retained
     * size is ever hashed, so the confirmation reads at most the bytes the budget
     * already charged. A receipt never describes bytes other than the ones the retention
     * tree held at capture time.
     */
    private fun mintReceiptFromStore(blob: Path, staged: BoundedCopy, relativePath: String): CaptureReceipt {
        if (!readAttributesNoFollow(blob).isRegularFile) {
            throw ArchiveCaptureRefusal(
                "the digest address of '$relativePath' is not a regular stored file",
            )
        }
        val storedSize = Files.size(blob)
        val storedSha = if (storedSize == staged.size) Sha256.ofFile(blob) else ""
        if (storedSize != staged.size || storedSha != staged.sha256) {
            throw ArchiveCaptureRefusal(
                "the digest address of '$relativePath' does not hold the bytes its name promises",
            )
        }
        return verifiedReceipt(relativePath, storedSha, storedSize)
    }

    /**
     * Copies the staged bytes into the visible name, with the semantics the retention
     * layout has always offered: identical bytes keep the stored file closed, changed
     * bytes replace it, and every write is verified against the digest measured while
     * the staging copy landed.
     */
    private fun captureVisible(
        staging: Path,
        staged: BoundedCopy,
        target: Path,
        relativePath: String,
        retentionRoot: Path,
        retained: RetainedArtefacts,
    ) {
        if (!copyVerified(staging, target, staged, relativePath)) {
            // Identical stored bytes are kept closed: the copy this attempt did not
            // write is not this attempt's to remove.
            return
        }
        // The visible copy is this attempt's from the moment it lands: a copy that fails
        // its verification is still a copy this attempt must take back.
        retained.visibleWritten(target, staged.sha256)
        // Re-read what the visible copy became, and refuse the capture when the store
        // does not carry what the staging copy retained. The containment walk repeats
        // too: a link planted between the copy and this read would otherwise leave the
        // receipt describing bytes that are no longer under the retention root.
        requireStoredInsideRetention(target.parent, retentionRoot)
        if (!readAttributesNoFollow(target).isRegularFile) {
            throw ArchiveCaptureRefusal("stored capture for '$relativePath' is not a regular file")
        }
        // The size is read before any content: only a target holding exactly the staged
        // size is ever hashed.
        val capturedSize = Files.size(target)
        val capturedSha = if (capturedSize == staged.size) Sha256.ofFile(target) else ""
        if (capturedSha != staged.sha256 || capturedSize != staged.size) {
            throw ArchiveCaptureRefusal(
                "captured bytes for '$relativePath' do not match the staged copy after the copy",
            )
        }
    }

    /**
     * Streams [source] to [dest], refusing unless [dest] holds exactly [expected].
     *
     * Returns whether this call wrote: a target already holding the staged bytes is kept
     * closed, which keeps the write-once sharing of identical captures. A partial copy
     * is removed before any refusal leaves, so a failed verification never retains bytes
     * the receipt must not name.
     */
    private fun copyVerified(source: Path, dest: Path, expected: BoundedCopy, relativePath: String): Boolean {
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
            // NOFOLLOW: under that option a symbolic link is not `isRegularFile`, so one
            // predicate refuses both the link — whose write would land outside the store —
            // and any other special node at the position the capture wants for itself.
            // The size is read before any content: only a target holding exactly the
            // staged size is ever hashed.
            if (!readAttributesNoFollow(dest).isRegularFile) {
                throw ArchiveCaptureRefusal(
                    "archive target for '$relativePath' is not a regular stored file: refusing to write through it",
                )
            }
            if (Files.size(dest) == expected.size && Sha256.ofFile(dest) == expected.sha256) {
                return false
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        try {
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(
                    dest,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                ).use { output ->
                    val chunk = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(chunk)
                        if (read <= 0) break
                        output.write(chunk, 0, read)
                        digest.update(chunk, 0, read)
                        count += read
                    }
                }
            }
        } catch (failure: Exception) {
            takeBack(dest, failure)
            throw failure
        }
        if (count != expected.size || Sha256.finish(digest) != expected.sha256) {
            val failure = ArchiveCaptureRefusal(
                "captured bytes for '$relativePath' do not match the staged copy after the copy",
            )
            takeBack(dest, failure)
            throw failure
        }
        return true
    }

    /**
     * Removes a copy this attempt no longer needs, attaching a removal that fails to
     * [cause] instead of replacing it: the failure that stopped the capture stays the
     * one the caller reads.
     */
    private fun takeBack(path: Path, cause: Throwable) {
        try {
            Files.deleteIfExists(path)
        } catch (cleanupFailure: Exception) {
            cause.addSuppressed(cleanupFailure)
        }
    }

    private fun readAttributesNoFollow(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    /**
     * Reads a capture back from its digest address, verified against the receipt.
     *
     * The address is resolved from the receipt's own run and stage — a receipt names
     * the location its bytes live at, whatever adapter instance answers the read —
     * and the same guards the write applied hold the read: the zone must sit inside
     * the retention tree, the node at the address must be a regular file (a link
     * planted there is refused, never followed), and the bytes must carry the digest
     * the receipt names before any of them leaves the store. Verification and
     * delivery share ONE opening: the digest is computed over the exact bytes
     * [readStoredBytesOnce] consumed, so no node swapped after the read can deliver
     * bytes that were not themselves verified.
     */
    override fun openCapture(receipt: CaptureReceipt): CapturedBytesResult {
        try {
            val resolver = WorkspaceResolver(controlDirRoot, workspaceBase)
            val archiveDir = resolver.resolveArchiveDir(receipt.runId, receipt.stageName)
            val blobDir = archiveDir.resolve(BLOB_ZONE)
            val retentionRoot = archiveDir.parent!!.parent.toRealPath()
            requireStoredInsideRetention(blobDir, retentionRoot)
            val blob = blobDir.resolve(receipt.blobId.value)
            if (!Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' holds no capture",
                )
            }
            if (!readAttributesNoFollow(blob).isRegularFile) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' is not a regular stored file",
                )
            }
            if (receipt.size > ArchiveArtifactsOperations.MAX_READ_BACK_BYTES) {
                return CapturedBytesRefusal(
                    "the receipt of '${receipt.name.value}' names ${receipt.size} bytes, " +
                        "over the read-back ceiling of ${ArchiveArtifactsOperations.MAX_READ_BACK_BYTES}",
                )
            }
            val delivered = readStoredBytesOnce(blob, receipt.size)
            // The digest is taken over THE DELIVERED BYTES — the ones this call read
            // through the single authorized opening — never over a second read of the
            // path, which a node swapped in between could answer for with other bytes.
            val deliveredSha = Sha256.ofBytes(delivered)
            if (deliveredSha != receipt.blobId.value) {
                return CapturedBytesRefusal(
                    "the digest address of '${receipt.name.value}' holds bytes digesting to " +
                        "$deliveredSha, the receipt names ${receipt.blobId.value}",
                )
            }
            return CapturedBytes(delivered)
        } catch (e: Exception) {
            return CapturedBytesRefusal(
                "the capture of '${receipt.name.value}' could not be read back: ${e.message ?: "unknown"}",
            )
        }
    }

    /**
     * Opens the digest address ONCE and consumes exactly [expectedSize] bytes through
     * that single opening.
     *
     * The opening is the whole point: `NOFOLLOW_LINKS` makes the operating system bind
     * the channel to the node the address named at open time (a final-symbolic link is
     * refused at the open, on platforms whose file store supports the option; one that
     * does not throws here and the caller answers with a refusal, never with
     * link-followed bytes), the size is fstat'd from that same channel, and the read
     * cannot be diverted by swapping the node afterwards — the channel holds the node.
     * The consumption is bounded: allocation happens only once the open's own fstat
     * confirms [expectedSize], the loop stops at that many bytes, and one extra probe
     * read refuses a node that GREW beyond the receipt's promise instead of truncating
     * it silently. An address that shrank below the promise is refused the same way.
     *
     * It is `internal open` because the window this closes — between the authorized
     * opening and the delivery of its bytes — cannot be made deterministic by timing a
     * second thread against production code. The test subclass drives the swap through
     * this seam, so the race is decided by call order, never by a sleep.
     */
    internal open fun readStoredBytesOnce(blob: Path, expectedSize: Long): ByteArray {
        FileChannel.open(blob, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val storedSize = channel.size()
            if (storedSize != expectedSize) {
                throw ArchiveCaptureRefusal(
                    "the address holds $storedSize bytes, the receipt names $expectedSize",
                )
            }
            val bytes = ByteArray(expectedSize.toInt())
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw ArchiveCaptureRefusal(
                        "the address yielded ${buffer.position()} of the $expectedSize bytes the receipt names",
                    )
                }
            }
            if (channel.read(ByteBuffer.allocate(1)) > 0) {
                throw ArchiveCaptureRefusal(
                    "the address grew beyond the $expectedSize bytes the receipt names",
                )
            }
            return bytes
        }
    }

    private fun verifiedReceipt(relativePath: String, sha256: String, size: Long): CaptureReceipt =
        CaptureReceipt(
            captureId = ArtifactId.mint(),
            runId = runIdString,
            stageName = stageIdentity.name,
            name = ArtifactName(relativePath),
            blobId = BlobId(sha256),
            size = size,
        )

    /**
     * The bytes of a capture must land under the retention root, physically: a link
     * planted anywhere along the destination resolves the real path out of the store, and
     * [Path.startsWith] over real paths is what says so.
     */
    private fun requireStoredInsideRetention(path: Path, retentionRoot: Path) {
        if (!path.toRealPath().startsWith(retentionRoot)) {
            throw ArchiveCaptureRefusal("archive destination under '$path' resolves outside the retention root")
        }
    }
}
