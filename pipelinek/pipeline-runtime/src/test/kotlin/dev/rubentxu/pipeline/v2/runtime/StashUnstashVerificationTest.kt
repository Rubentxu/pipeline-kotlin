package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StashRestored
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The restore contrast of the stash adapter, exercised through `unstash` itself.
 *
 * A published generation is restored only when its tree is exactly what its manifest
 * records — same files, same sizes, same digests — and a refusal preserves the
 * previous destination instead of confirming a partial restore. The intact control
 * is the other half of the same table: it restores the stashed bytes over a previous
 * destination. A new `into` directory restores under the same confinement. The flat
 * legacy layout carries no manifest, so its explicit limit is pinned too: no record
 * exists to contrast against, and the walk-found set is what restores.
 */
class StashUnstashVerificationTest {

    @TempDir
    lateinit var tempDir: Path

    /** Keeps every appended event so a row can assert on what the sink was told. */
    private class RecordingSink : EventSink {
        val appended = mutableListOf<DomainEvent>()
        override fun append(event: DomainEvent) {
            appended.add(event)
        }
        override fun eventsFor(runId: String): Sequence<DomainEvent> = appended.asSequence()
    }

    private val workspace: Path get() = tempDir.resolve("ws")
    private val controlRoot: Path get() = tempDir.resolve("control")

    private fun prepare(): RecordingSink {
        Files.createDirectories(workspace)
        Files.createDirectories(controlRoot)
        return RecordingSink()
    }

    private fun adapter(sink: EventSink) =
        StashOperationsAdapter(
            runIdString = "run-1",
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(
                workspace = WorkspaceLease.Managed(workspace),
                cwd = workspace,
            ),
        )

    /** The directory a stash name owns inside the run's local store. */
    private fun nameDir(name: String): Path =
        controlRoot.resolve("stashes").resolve("run-1").resolve(name)

    private fun writeWorkspaceFile(rel: String, content: String) {
        val target = workspace.resolve(rel)
        Files.createDirectories(target.parent)
        Files.writeString(target, content)
    }

    /** Stashes two files under `src/` and returns the published snapshot tree. */
    private fun stashTwoFiles(sink: EventSink): Path {
        writeWorkspaceFile("src/a.txt", "contenido-a")
        writeWorkspaceFile("src/deep/b.txt", "contenido-b")
        val stashed = adapter(sink).stash(StashInput(name = "files", includes = "src/**"))
        assertInstanceOf(StashSuccess::class.java, stashed)
        return nameDir("files").resolve("gen-1").resolve(StashStoreLayout.SNAPSHOT_DIR)
    }

    /** Places previous bytes at both restore destinations. */
    private fun previousDestination() {
        writeWorkspaceFile("src/a.txt", "previous-a")
        writeWorkspaceFile("src/deep/b.txt", "previous-b")
    }

    private fun assertPreviousIntact(sink: RecordingSink) {
        assertEquals("previous-a", Files.readString(workspace.resolve("src/a.txt")))
        assertEquals("previous-b", Files.readString(workspace.resolve("src/deep/b.txt")))
        assertFalse(
            sink.appended.any { it is StashRestored },
            "a refused restore must not announce a restoration",
        )
    }

    private fun assertScriptRefusal(result: StashResult): StashFailed {
        val failure = assertInstanceOf(StashFailed::class.java, result)
        assertEquals(FailureKind.SCRIPT, failure.failureKind)
        return failure
    }

    @Test
    fun `an intact generation restores the stashed bytes over a previous destination`() {
        val sink = prepare()
        stashTwoFiles(sink)
        previousDestination()

        val restored = adapter(sink).unstash(UnstashInput(name = "files"))

        val success = assertInstanceOf(StashRestoredResult::class.java, restored)
        assertEquals("contenido-a", Files.readString(workspace.resolve("src/a.txt")))
        assertEquals("contenido-b", Files.readString(workspace.resolve("src/deep/b.txt")))
        val manifest = StashManifest.readFrom(nameDir("files").resolve("gen-1"))
        assertEquals(
            manifest.rows.sortedBy { it.name.value }.map { Triple(it.name.value, it.blobId.value, it.size) },
            success.entries.sortedBy { it.relPath }.map { Triple(it.relPath, it.sha256, it.sizeBytes) },
            "the restored entries must state exactly the manifest rows",
        )
        assertEquals(1, sink.appended.count { it is StashRestored })
    }

    @Test
    fun `an altered snapshot file is refused and the previous destination survives`() {
        val sink = prepare()
        val snapshot = stashTwoFiles(sink)
        previousDestination()
        // Same length, different bytes: only the digest contrast can refuse this.
        Files.writeString(snapshot.resolve("src/a.txt"), "contenido-X")

        val failure = assertScriptRefusal(adapter(sink).unstash(UnstashInput(name = "files")))

        assertTrue(
            failure.message.contains("'a.txt'"),
            "the refusal must name the altered file, was: ${failure.message}",
        )
        assertPreviousIntact(sink)
    }

    @Test
    fun `an added snapshot file is refused and the previous destination survives`() {
        val sink = prepare()
        val snapshot = stashTwoFiles(sink)
        previousDestination()
        Files.writeString(snapshot.resolve("src/extra.txt"), "extra")

        val failure = assertScriptRefusal(adapter(sink).unstash(UnstashInput(name = "files")))

        assertTrue(
            failure.message.contains("src/extra.txt"),
            "the refusal must name the unrecorded file, was: ${failure.message}",
        )
        assertPreviousIntact(sink)
        assertFalse(
            Files.exists(workspace.resolve("src/extra.txt")),
            "an unrecorded file must never reach the workspace",
        )
    }

    @Test
    fun `a missing snapshot file is refused and the previous destination survives`() {
        val sink = prepare()
        val snapshot = stashTwoFiles(sink)
        previousDestination()
        Files.delete(snapshot.resolve("src/deep/b.txt"))

        val failure = assertScriptRefusal(adapter(sink).unstash(UnstashInput(name = "files")))

        assertTrue(
            failure.message.contains("src/deep/b.txt"),
            "the refusal must name the missing file, was: ${failure.message}",
        )
        assertPreviousIntact(sink)
    }

    @Test
    fun `unstash into a directory that does not exist yet restores under confinement`() {
        val sink = prepare()
        stashTwoFiles(sink)
        Files.delete(workspace.resolve("src/a.txt"))
        Files.delete(workspace.resolve("src/deep/b.txt"))
        Files.delete(workspace.resolve("src/deep"))
        Files.delete(workspace.resolve("src"))

        val restored = adapter(sink).unstash(UnstashInput(name = "files", into = "restored/nested"))

        assertInstanceOf(StashRestoredResult::class.java, restored)
        assertEquals("contenido-a", Files.readString(workspace.resolve("restored/nested/src/a.txt")))
        assertEquals("contenido-b", Files.readString(workspace.resolve("restored/nested/src/deep/b.txt")))
    }

    @Test
    fun `unstash into a new directory under tamper restores nothing there`() {
        val sink = prepare()
        val snapshot = stashTwoFiles(sink)
        Files.writeString(snapshot.resolve("src/a.txt"), "contenido-X")

        assertScriptRefusal(adapter(sink).unstash(UnstashInput(name = "files", into = "restored")))

        assertFalse(
            Files.exists(workspace.resolve("restored/src/a.txt")),
            "a refused restore must not land bytes in the new directory",
        )
        assertFalse(
            Files.exists(workspace.resolve("restored/src/deep/b.txt")),
            "a refused restore must not land bytes in the new directory",
        )
    }

    @Test
    fun `a destination directory where a file belongs is refused without touching it`() {
        val sink = prepare()
        stashTwoFiles(sink)
        Files.delete(workspace.resolve("src/a.txt"))
        Files.createDirectories(workspace.resolve("src/a.txt"))
        writeWorkspaceFile("src/deep/b.txt", "previous-b")

        assertScriptRefusal(adapter(sink).unstash(UnstashInput(name = "files")))

        assertTrue(
            Files.isDirectory(workspace.resolve("src/a.txt")),
            "the directory standing in the way must survive the refusal",
        )
        assertEquals("previous-b", Files.readString(workspace.resolve("src/deep/b.txt")))
    }

    @Test
    fun `a legacy flat stash without a manifest restores what the walk finds`() {
        val sink = prepare()
        val flat = nameDir("files")
        Files.createDirectories(flat.resolve("sub"))
        Files.writeString(flat.resolve("payload.txt"), "legacy-payload")
        Files.writeString(flat.resolve("sub/more.txt"), "legacy-more")

        val restored = adapter(sink).unstash(UnstashInput(name = "files", into = "legacy-out"))

        val success = assertInstanceOf(StashRestoredResult::class.java, restored)
        assertEquals(
            setOf("payload.txt", "sub/more.txt"),
            success.entries.map { it.relPath }.toSet(),
            "without a manifest there is no record to contrast: the walk-found set restores",
        )
        assertEquals("legacy-payload", Files.readString(workspace.resolve("legacy-out/payload.txt")))
        assertEquals("legacy-more", Files.readString(workspace.resolve("legacy-out/sub/more.txt")))
    }

    private fun modeOf(path: Path): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    @Test
    fun `a restore keeps the private POSIX modes the stash captured`() {
        val sink = prepare()
        val modes = linkedMapOf(
            "src/private.txt" to "rw-------",
            "src/tool.sh" to "rwx------",
            "src/plain.txt" to "rw-r--r--",
            "src/script.sh" to "rwxr-xr-x",
        )
        for ((rel, mode) in modes) {
            writeWorkspaceFile(rel, "bytes-of-$rel")
            Files.setPosixFilePermissions(workspace.resolve(rel), PosixFilePermissions.fromString(mode))
        }

        val stashed = adapter(sink).stash(StashInput(name = "files", includes = "src/**"))
        assertInstanceOf(StashSuccess::class.java, stashed)

        for (rel in modes.keys) {
            Files.delete(workspace.resolve(rel))
        }
        val restored = adapter(sink).unstash(UnstashInput(name = "files"))
        assertInstanceOf(StashRestoredResult::class.java, restored)

        for ((rel, mode) in modes) {
            assertEquals(mode, modeOf(workspace.resolve(rel)), "the restored mode of '$rel'")
            assertEquals("bytes-of-$rel", Files.readString(workspace.resolve(rel)))
        }
    }

    @Test
    fun `an into destination blocked by a regular file returns StashFailed instead of escaping`() {
        val sink = prepare()
        stashTwoFiles(sink)
        Files.writeString(workspace.resolve("blocker"), "a file, not a directory")

        val blockedItself = adapter(sink).unstash(UnstashInput(name = "files", into = "blocker"))
        assertScriptRefusal(blockedItself)

        val blockedBelow = adapter(sink).unstash(UnstashInput(name = "files", into = "blocker/sub"))
        val failure = assertInstanceOf(StashFailed::class.java, blockedBelow)
        assertEquals(FailureKind.INFRASTRUCTURE, failure.failureKind)

        assertFalse(
            sink.appended.any { it is StashRestored },
            "a destination that could not be prepared must not announce a restoration",
        )
    }
}
