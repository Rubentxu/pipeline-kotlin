package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.workspace.ExecutionLocation
import dev.rubentxu.pipeline.v2.domain.workspace.WorkspaceLease
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.StashCreated
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedStashStore
import dev.rubentxu.pipeline.v2.runtime.capture.StashFileContent
import dev.rubentxu.pipeline.v2.runtime.capture.RetainedStashGenerationId
import dev.rubentxu.pipeline.v2.runtime.capture.StashGenerationRefusal
import dev.rubentxu.pipeline.v2.runtime.capture.StashGenerationResult
import dev.rubentxu.pipeline.v2.runtime.capture.StashGenerationStreamReadPort
import dev.rubentxu.pipeline.v2.runtime.capture.StashGenerationStreamResult
import dev.rubentxu.pipeline.v2.runtime.capture.StashImportEntry
import dev.rubentxu.pipeline.v2.runtime.capture.StashImportManifest
import dev.rubentxu.pipeline.v2.runtime.capture.StashStreamFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The laws of a stash that leaves its run and enters another one.
 *
 * - A generation is read back by its identity with the bytes its capture secured, verified
 *   against the recorded digest; a tampered, absent or unnameable generation, or one whose
 *   record carries no digest for a file, is refused.
 * - A generation written out in the import format and imported by a NEW run is restored by
 *   that run's `unstash` byte for byte, with the permission the import declares.
 * - An import whose path leaves the stash, whose files or names collide, whose digest is not
 *   the declared one, or whose source is a link leaving the import is refused, and nothing of
 *   any import of the call stays in the store.
 */
class StashGenerationImportLawTest {

    @TempDir
    lateinit var tempDir: Path

    private class RecordingSink : EventSink {
        val appended = mutableListOf<DomainEvent>()
        override fun append(event: DomainEvent) {
            appended.add(event)
        }
        override fun eventsFor(runId: String): Sequence<DomainEvent> = appended.asSequence()
    }

    private val controlRoot: Path get() = tempDir.resolve("control")

    private fun workspaceOf(runId: String): Path = Files.createDirectories(tempDir.resolve("ws-$runId"))

    private fun adapter(runId: String, sink: EventSink): StashOperationsAdapter {
        val workspace = workspaceOf(runId)
        return StashOperationsAdapter(
            runIdString = runId,
            stageIdentity = StageIdentity(name = "stage-a", index = 0),
            controlDirRoot = controlRoot,
            eventSink = sink,
            executionLocation = ExecutionLocation(WorkspaceLease.Managed(workspace), workspace),
        )
    }

    private fun store() = RetainedStashStore(controlRoot)

    private fun snapshotOf(runId: String, name: String, generation: Int): Path =
        controlRoot.resolve("stashes").resolve(runId).resolve(name)
            .resolve("gen-$generation").resolve(StashStoreLayout.SNAPSHOT_DIR)

    /** Takes a stash of everything under `out` in [runId] with the given files, and returns its event. */
    private fun stashIn(runId: String, name: String, files: Map<String, String>, sink: RecordingSink): StashCreated {
        val workspace = workspaceOf(runId)
        for ((relPath, text) in files) {
            val file = workspace.resolve(relPath)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        assertInstanceOf(StashSuccess::class.java, adapter(runId, sink).stash(StashInput(name, "out/**")))
        return sink.appended.filterIsInstance<StashCreated>().last()
    }

    private fun contentOf(id: RetainedStashGenerationId): StashGenerationResult.Content =
        assertInstanceOf(StashGenerationResult.Content::class.java, store().open(id))

    private fun refusalOf(id: RetainedStashGenerationId): StashGenerationRefusal =
        assertInstanceOf(StashGenerationResult.Refused::class.java, store().open(id)).refusal

    // ── Reading a generation back ───────────────────────────────────────────────────────────

    @Test
    fun `a generation replaced by a link after discovery cannot redirect a file read`() {
        stashIn("run-a", "bundle", mapOf("out/a" to "first"), RecordingSink())
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val generation = assertInstanceOf(StashGenerationStreamResult.Content::class.java, store().openGenerationStream(id))
        val directory = snapshotOf("run-a", "bundle", 1).parent
        val moved = tempDir.resolve("outside-generation")
        Files.move(directory, moved)
        Files.createSymbolicLink(directory, moved.toAbsolutePath())
        Files.delete(moved.resolve("snapshot/out/a"))
        assertThrows(IOException::class.java) { generation.files.single().open() }
        generation.close()
    }

    @Test
    fun `a replacement generation in the same root cannot change a resolved snapshot`() {
        stashIn("run-a", "bundle", mapOf("out/a" to "same", "out/b" to "original"), RecordingSink())
        Files.delete(workspaceOf("run-a").resolve("out/b"))
        stashIn("run-a", "other", mapOf("out/a" to "same"), RecordingSink())
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val generation = assertInstanceOf(StashGenerationStreamResult.Content::class.java, store().openGenerationStream(id))
        val location = snapshotOf("run-a", "bundle", 1).parent
        val original = tempDir.resolve("original-generation")
        Files.move(location, original)
        Files.move(snapshotOf("run-a", "other", 1).parent, location)
        val files = generation.files.associateBy { it.relPath }
        assertEquals(setOf("out/a", "out/b"), files.keys)
        assertArrayEquals("original".toByteArray(), files.getValue("out/b").open().use { it.readBytes() })
        generation.close()
        assertThrows(IOException::class.java) { files.getValue("out/a").open() }
    }

    @Test
    fun `the generation keeps its original root when the path is replaced`() {
        stashIn("run-a", "bundle", mapOf("out/a" to "first"), RecordingSink())
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val generation = assertInstanceOf(StashGenerationStreamResult.Content::class.java, store().openGenerationStream(id))
        val original = tempDir.resolve("original-root")
        val external = tempDir.resolve("external-root")
        Files.move(controlRoot, original)
        Files.walk(original).use { paths ->
            paths.forEach { path ->
                val target = external.resolve(original.relativize(path).toString())
                if (Files.isDirectory(path)) Files.createDirectories(target) else Files.copy(path, target)
            }
        }
        Files.createSymbolicLink(controlRoot, external)
        Files.delete(original.resolve("stashes/run-a/bundle/gen-1/snapshot/out/a"))
        assertThrows(IOException::class.java) { generation.files.single().open() }
        generation.close()
        assertThrows(IOException::class.java) { generation.files.single().open() }
        assertInstanceOf(StashGenerationStreamResult.Refused::class.java, store().openGenerationStream(id))
    }

    @Test
    fun `a foreign module can implement the stream port`() {
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val provider = object : StashGenerationStreamReadPort {
            override fun openGenerationStream(id: RetainedStashGenerationId): StashGenerationStreamResult =
                StashGenerationStreamResult.Content(
                    id,
                    listOf(StashStreamFile("a", Sha256.ofText("x"), 1, false) { ByteArrayInputStream("x".toByteArray()) }),
                )
        }
        val result = assertInstanceOf(StashGenerationStreamResult.Content::class.java, provider.openGenerationStream(id))
        assertArrayEquals("x".toByteArray(), result.files.single().open().use { it.readBytes() })
    }

    @Test
    fun `many unrecorded files refuse an incremental generation`() {
        stashIn("run-a", "bundle", mapOf("out/a" to "first"), RecordingSink())
        val snapshot = snapshotOf("run-a", "bundle", 1)
        repeat(1000) { Files.writeString(snapshot.resolve("out/extra-$it"), "x") }
        val result = assertInstanceOf(
            StashGenerationStreamResult.Refused::class.java,
            store().openGenerationStream(RetainedStashGenerationId("run-a", "bundle", 1)),
        )
        assertInstanceOf(StashGenerationRefusal.Unreadable::class.java, result.refusal)
    }

    @Test
    fun `incremental stash reads each retained file and detects corruption without changing the array contract`() {
        stashIn("run-a", "bundle", mapOf("out/a" to "first", "out/b" to "second"), RecordingSink())
        val id = RetainedStashGenerationId("run-a", "bundle", 1)
        val generation = assertInstanceOf(StashGenerationStreamResult.Content::class.java, store().openGenerationStream(id))
        val files = generation.files.associateBy { it.relPath }
        val first = files.getValue("out/a")
        assertEquals(5L, first.sizeBytes)
        val stream = first.open()
        val buffer = ByteArray(2)
        val bytes = ByteArrayOutputStream()
        stream.use {
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                bytes.write(buffer, 0, n)
            }
        }
        assertArrayEquals("first".toByteArray(), bytes.toByteArray())
        val abandoned = files.getValue("out/b").open()
        abandoned.read()
        abandoned.close()
        assertThrows(IOException::class.java) { abandoned.read() }
        assertEquals(2, contentOf(id).files.size)
        Files.writeString(snapshotOf("run-a", "bundle", 1).resolve("out/a"), "wrong")
        assertThrows(IOException::class.java) { first.open().use { it.readBytes() } }
        assertInstanceOf(StashGenerationRefusal.Diverged::class.java, refusalOf(id))
        generation.close()
    }

    @Test
    fun `each generation reads back the bytes its capture secured, verified, after a restash`() {
        val sink = RecordingSink()
        val first = stashIn("run-a", "bundle", mapOf("out/app.txt" to "first", "out/lib/x.txt" to "lib"), sink)
        val second = stashIn("run-a", "bundle", mapOf("out/app.txt" to "second"), sink)

        assertEquals(1, first.generation, "the first stash of a name states generation 1")
        assertEquals(2, second.generation, "a restash states the next generation")

        val generationOne = contentOf(RetainedStashGenerationId("run-a", "bundle", 1))
        val read = generationOne.files.associateBy { it.relPath }
        assertEquals(setOf("out/app.txt", "out/lib/x.txt"), read.keys)
        assertArrayEquals("first".toByteArray(), read.getValue("out/app.txt").bytes, "generation 1 is not rewritten")
        for (file in generationOne.files) {
            assertEquals(Sha256.ofBytes(file.bytes), file.sha256, "the bytes handed out are the bytes digested")
        }
        assertEquals(
            first.files.map { it.relPath to it.sha256 }.toSet(),
            generationOne.files.map { it.relPath to it.sha256 }.toSet(),
            "the read-back names exactly what the event of that capture named",
        )
        val generationTwo = contentOf(RetainedStashGenerationId("run-a", "bundle", 2))
        assertArrayEquals(
            "second".toByteArray(),
            generationTwo.files.single { it.relPath == "out/app.txt" }.bytes,
        )
    }

    @Test
    fun `a stored byte that no longer matches the recorded digest refuses the generation`() {
        val sink = RecordingSink()
        stashIn("run-a", "bundle", mapOf("out/app.txt" to "intact"), sink)
        Files.writeString(snapshotOf("run-a", "bundle", 1).resolve("out/app.txt"), "intakt")

        val refusal = refusalOf(RetainedStashGenerationId("run-a", "bundle", 1))

        val diverged = assertInstanceOf(StashGenerationRefusal.Diverged::class.java, refusal)
        assertEquals("out/app.txt", diverged.relPath)
        assertEquals(Sha256.ofBytes("intakt".toByteArray()), diverged.actualSha256)
    }

    @Test
    fun `an absent generation, run or name is unknown and an unnameable identity names nothing`() {
        val sink = RecordingSink()
        stashIn("run-a", "bundle", mapOf("out/app.txt" to "x"), sink)

        for (id in listOf(
            RetainedStashGenerationId("run-a", "bundle", 2),
            RetainedStashGenerationId("run-a", "other", 1),
            RetainedStashGenerationId("run-z", "bundle", 1),
            RetainedStashGenerationId("run-a", "..", 1),
            RetainedStashGenerationId("..", "run-a", 1),
            RetainedStashGenerationId("run-a", "bundle", 0),
        )) {
            assertInstanceOf(StashGenerationRefusal.UnknownGeneration::class.java, refusalOf(id), "$id")
        }
    }

    @Test
    fun `a tree that holds a file the record does not name, or misses one it names, is unreadable`() {
        val sink = RecordingSink()
        stashIn("run-a", "extra", mapOf("out/app.txt" to "x"), sink)
        stashIn("run-a", "missing", mapOf("out/app.txt" to "x", "out/b.txt" to "y"), sink)
        Files.writeString(snapshotOf("run-a", "extra", 1).resolve("out/planted.txt"), "planted")
        Files.delete(snapshotOf("run-a", "missing", 1).resolve("out/b.txt"))

        assertInstanceOf(
            StashGenerationRefusal.Unreadable::class.java,
            refusalOf(RetainedStashGenerationId("run-a", "extra", 1)),
        )
        assertInstanceOf(
            StashGenerationRefusal.Unreadable::class.java,
            refusalOf(RetainedStashGenerationId("run-a", "missing", 1)),
        )
    }

    @Test
    fun `a record whose file carries no digest, or one that is not a digest, is unreadable`() {
        val sink = RecordingSink()
        stashIn("run-a", "absent", mapOf("out/app.txt" to "x"), sink)
        stashIn("run-a", "garbled", mapOf("out/app.txt" to "x"), sink)
        rewriteDigests("absent", 1) { row -> JsonObject(row - "sha256") }
        rewriteDigests("garbled", 1) { row -> JsonObject(row + ("sha256" to JsonPrimitive("not-a-digest"))) }

        for (name in listOf("absent", "garbled")) {
            assertInstanceOf(
                StashGenerationRefusal.Unreadable::class.java,
                refusalOf(RetainedStashGenerationId("run-a", name, 1)),
                name,
            )
        }
    }

    /** Rewrites every file row of the record of [name] at [generation] in `run-a`. */
    private fun rewriteDigests(name: String, generation: Int, rewrite: (JsonObject) -> JsonObject) {
        val record = controlRoot.resolve("stashes/run-a/$name/gen-$generation").resolve(StashManifest.MANIFEST_FILE_NAME)
        val document = Json.parseToJsonElement(Files.readString(record)).jsonObject
        val files = document.getValue("files").jsonArray.map { rewrite(it.jsonObject) }
        Files.writeString(record, JsonObject(document + ("files" to JsonArray(files))).toString())
    }

    // ── Importing into a new run ────────────────────────────────────────────────────────────

    @Test
    fun `a generation exported and imported by a new run is restored by its unstash byte for byte`() {
        val sink = RecordingSink()
        val workspaceA = workspaceOf("run-a")
        stashIn("run-a", "bundle", mapOf("out/app.txt" to "payload", "out/bin/tool.sh" to "#!/bin/sh\necho hi\n"), sink)
        Files.setPosixFilePermissions(workspaceA.resolve("out/bin/tool.sh"), PosixFilePermissions.fromString("rwxr-xr-x"))
        stashIn("run-a", "bundle", emptyMap(), sink)
        val exported = contentOf(RetainedStashGenerationId("run-a", "bundle", 2))
        val importDir = tempDir.resolve("import-bundle")
        StashImportManifest.write(importDir, "bundle", exported.files)

        val outcome = StashImporter(controlRoot, "run-b").import(listOf(importDir))

        assertEquals(StashImportOutcome.Imported(listOf("bundle")), outcome)
        val restored = adapter("run-b", RecordingSink()).unstash(UnstashInput("bundle"))
        assertInstanceOf(StashRestoredResult::class.java, restored)
        val workspaceB = workspaceOf("run-b")
        for (file in exported.files) {
            assertArrayEquals(file.bytes, Files.readAllBytes(workspaceB.resolve(file.relPath)), file.relPath)
        }
        assertTrue(
            PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(workspaceB.resolve("out/bin/tool.sh")),
            "a file the import declares executable is restored executable",
        )
        assertFalse(
            PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(workspaceB.resolve("out/app.txt")),
            "a file the import does not declare executable is not",
        )
        val imported = contentOf(RetainedStashGenerationId("run-b", "bundle", 1))
        assertEquals(
            exported.files.map { it.relPath to it.sha256 }.toSet(),
            imported.files.map { it.relPath to it.sha256 }.toSet(),
            "the import is the first generation of the name in the new run, with the same record",
        )
    }

    @Test
    fun `the same import delivered again to the same run is held, not placed twice`() {
        val importDir = importOf("bundle", "a.txt" to "a")
        val importer = StashImporter(controlRoot, "run-b")

        assertEquals(StashImportOutcome.Imported(listOf("bundle")), importer.import(listOf(importDir)))
        assertEquals(StashImportOutcome.Imported(listOf("bundle")), importer.import(listOf(importDir)))
        assertEquals("gen-1", currentOf("run-b", "bundle"))
    }

    @Test
    fun `a path that leaves the stash is refused and nothing is placed`() {
        val good = importOf("good", "a.txt" to "a")
        val escaping = handWrittenImport("escaping", "../outside.txt", "x".toByteArray())

        val refused = refusedOf(StashImporter(controlRoot, "run-b").import(listOf(good, escaping)))

        assertEquals(StashImportRefusalKind.INVALID, refused.kind)
        assertEquals(escaping, refused.directory)
        assertFalse(Files.exists(nameDirOf("run-b", "good")), "the import is all or nothing")
        assertFalse(Files.exists(tempDir.resolve("control/stashes/run-b/outside.txt")))
    }

    @Test
    fun `two files on one path, two imports of one name and a held name with other bytes collide`() {
        val duplicatePath = tempDir.resolve("dup")
        Files.createDirectories(duplicatePath.resolve(StashImportManifest.FILES_DIR))
        Files.writeString(duplicatePath.resolve("files/a.txt"), "a")
        val entry = StashImportEntry("a.txt", Sha256.ofBytes("a".toByteArray()), 1L)
        Files.writeString(
            duplicatePath.resolve(StashImportManifest.MANIFEST_FILE_NAME),
            StashImportManifest("dup", listOf(entry, entry)).toJson(),
        )
        assertEquals(
            StashImportRefusalKind.COLLISION,
            refusedOf(StashImporter(controlRoot, "run-b").import(listOf(duplicatePath))).kind,
        )

        val first = importOf("same", "a.txt" to "a")
        val second = importOf("same", "b.txt" to "b")
        assertEquals(
            StashImportRefusalKind.COLLISION,
            refusedOf(StashImporter(controlRoot, "run-c").import(listOf(first, second))).kind,
        )

        assertEquals(StashImportOutcome.Imported(listOf("same")), StashImporter(controlRoot, "run-d").import(listOf(first)))
        val refused = refusedOf(StashImporter(controlRoot, "run-d").import(listOf(second)))
        assertEquals(StashImportRefusalKind.COLLISION, refused.kind)
        assertArrayEquals(
            "a".toByteArray(),
            Files.readAllBytes(snapshotOf("run-d", "same", 1).resolve("a.txt")),
            "the name the run held keeps its bytes",
        )
    }

    @Test
    fun `a digest that is not the declared one is an integrity refusal`() {
        val importDir = importOf("bundle", "a.txt" to "declared")
        Files.writeString(importDir.resolve("files/a.txt"), "replaced")

        val refused = refusedOf(StashImporter(controlRoot, "run-b").import(listOf(importDir)))

        assertEquals(StashImportRefusalKind.INTEGRITY, refused.kind)
        assertFalse(Files.exists(nameDirOf("run-b", "bundle")))
    }

    @Test
    fun `a source reached through a link leaving the import is refused, wherever the link sits`() {
        val outside = Files.writeString(tempDir.resolve("secret.txt"), "secret")
        val outsideTree = Files.createDirectories(tempDir.resolve("elsewhere/deep"))
        Files.writeString(outsideTree.resolve("a.txt"), "secret")

        val fileLink = tempDir.resolve("file-link")
        Files.createDirectories(fileLink.resolve("files/sub"))
        Files.createSymbolicLink(fileLink.resolve("files/sub/a.txt"), outside)
        val ancestorLink = tempDir.resolve("ancestor-link")
        Files.createDirectories(ancestorLink.resolve("files"))
        Files.createSymbolicLink(ancestorLink.resolve("files/sub"), outsideTree.parent)

        for ((importDir, relPath) in listOf(fileLink to "sub/a.txt", ancestorLink to "sub/deep/a.txt")) {
            Files.writeString(
                importDir.resolve(StashImportManifest.MANIFEST_FILE_NAME),
                StashImportManifest(
                    "linked",
                    listOf(StashImportEntry(relPath, Sha256.ofBytes("secret".toByteArray()), 6L)),
                ).toJson(),
            )

            val refused = refusedOf(StashImporter(controlRoot, "run-b").import(listOf(importDir)))

            assertEquals(StashImportRefusalKind.INVALID, refused.kind, relPath)
            assertFalse(Files.exists(nameDirOf("run-b", "linked")), relPath)
        }
    }

    @Test
    fun `a file not declared executable is placed without execute permission whatever its source carried`() {
        val importDir = importOf("bundle", "tool.sh" to "#!/bin/sh\n")
        Files.setPosixFilePermissions(importDir.resolve("files/tool.sh"), PosixFilePermissions.fromString("rwxr-xr-x"))

        assertEquals(StashImportOutcome.Imported(listOf("bundle")), StashImporter(controlRoot, "run-b").import(listOf(importDir)))

        assertEquals(
            PosixFilePermissions.fromString("rw-r--r--"),
            Files.getPosixFilePermissions(snapshotOf("run-b", "bundle", 1).resolve("tool.sh")),
        )
    }

    private fun importOf(name: String, vararg files: Pair<String, String>): Path {
        val directory = tempDir.resolve("import-$name-${UUID.randomUUID()}")
        StashImportManifest.write(
            directory,
            name,
            files.map { (relPath, text) ->
                val bytes = text.toByteArray()
                StashFileContent(relPath, Sha256.ofBytes(bytes), executable = false, bytes = bytes)
            },
        )
        return directory
    }

    /** An import directory whose document names [relPath] as is, which [StashImportManifest.write] would refuse. */
    private fun handWrittenImport(name: String, relPath: String, bytes: ByteArray): Path {
        val directory = Files.createDirectories(tempDir.resolve("hand-$name").resolve(StashImportManifest.FILES_DIR)).parent
        Files.write(directory.resolve("files/payload"), bytes)
        Files.writeString(
            directory.resolve(StashImportManifest.MANIFEST_FILE_NAME),
            StashImportManifest(name, listOf(StashImportEntry(relPath, Sha256.ofBytes(bytes), bytes.size.toLong()))).toJson(),
        )
        return directory
    }

    private fun refusedOf(outcome: StashImportOutcome): StashImportOutcome.Refused =
        assertInstanceOf(StashImportOutcome.Refused::class.java, outcome)

    private fun nameDirOf(runId: String, name: String): Path =
        controlRoot.resolve("stashes").resolve(runId).resolve(name)

    private fun currentOf(runId: String, name: String): String =
        Files.readString(nameDirOf(runId, name).resolve(StashStoreLayout.CURRENT_POINTER)).trim()
}
