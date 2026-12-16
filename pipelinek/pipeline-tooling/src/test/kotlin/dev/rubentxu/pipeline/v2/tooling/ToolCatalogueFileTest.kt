package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolLock
import dev.rubentxu.pipeline.v2.domain.tool.ToolLockEntry
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.io.TempDir

/**
 * The file forms of the catalogue and the lock.
 *
 * The guarantee under trial is that both files are read as written into
 * the domain types whose guards hold the approval: a file that is not
 * whole loads as a named failure, and the lock that an installation writes
 * is the lock the next reader loads.
 */
class ToolCatalogueFileTest {

    @TempDir
    lateinit var temp: Path

    private fun writeCatalogue(text: String): Path {
        val file = temp.resolve("catalogue.json")
        Files.writeString(file, text)
        return file
    }

    private val validCatalogue = """
        {
          "schema": 1,
          "allowedBackends": ["fixture"],
          "allowedSources": ["fixture://approved/"],
          "offline": true,
          "limits": {"timeoutSeconds": 42, "maxOutputBytes": 4096},
          "recipes": [
            {
              "name": "probe", "version": "1", "platform": "linux-x64",
              "backend": "fixture", "toolSpec": "fixture:probe@1",
              "source": "fixture://approved/probe/1",
              "binDirs": ["bin"], "exports": {"PROBE_HOME": "."},
              "executables": ["bin/probe"]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `a written catalogue loads with its recipes limits and offline answer`() {
        val loaded = assertInstanceOf<CatalogueLoad.Loaded>(
            ToolCatalogueFile.loadCatalogue(writeCatalogue(validCatalogue)),
        )

        assertEquals(1, loaded.catalogue.recipes.size)
        assertEquals("fixture:probe@1", loaded.catalogue.recipes.single().toolSpec)
        assertTrue(loaded.catalogue.offline)
        assertEquals(42L, loaded.limits.timeoutSeconds)
        assertEquals(4096L, loaded.limits.maxOutputBytes)
        assertTrue(loaded.limits.maxInstalledBytes > 0)
    }

    @Test
    fun `a catalogue that is not whole loads as a named failure`() {
        assertInstanceOf<CatalogueLoad.Failed>(
            ToolCatalogueFile.loadCatalogue(writeCatalogue("not json")),
        )
        assertInstanceOf<CatalogueLoad.Failed>(
            ToolCatalogueFile.loadCatalogue(temp.resolve("missing.json")),
        )
        assertInstanceOf<CatalogueLoad.Failed>(
            ToolCatalogueFile.loadCatalogue(
                writeCatalogue(validCatalogue.replace("fixture:probe@1", "fixture:probe@latest")),
            ),
        )
    }

    @Test
    fun `the lock an installation writes is the lock the next reader loads`() {
        val lockPath = temp.resolve("tool-lock.json")
        val lock = ToolLock(
            entries = listOf(
                ToolLockEntry(
                    name = "probe",
                    version = "1",
                    platform = ToolPlatform("linux-x64"),
                    backend = "fixture",
                    toolSpec = "fixture:probe@1",
                    source = "fixture://approved/probe/1",
                    digest = Digest("sha256:abc"),
                ),
            ),
        )

        ToolCatalogueFile.writeLock(lockPath, lock)

        val loaded = assertInstanceOf<LockLoad.Loaded>(ToolCatalogueFile.loadLock(lockPath))
        assertEquals(lock, loaded.lock)
        val absent = assertInstanceOf<LockLoad.Loaded>(ToolCatalogueFile.loadLock(temp.resolve("absent.json")))
        assertTrue(absent.lock.entries.isEmpty())
        val broken = temp.resolve("broken-lock.json")
        Files.writeString(broken, "nope")
        assertInstanceOf<LockLoad.Failed>(ToolCatalogueFile.loadLock(broken))
    }

    private fun entry(name: String, digest: String) = ToolLockEntry(
        name = name,
        version = "1",
        platform = ToolPlatform("linux-x64"),
        backend = "fixture",
        toolSpec = "fixture:$name@1",
        source = "fixture://approved/$name/1",
        digest = Digest(digest),
    )

    private fun mergedOnBarrier(lockPath: Path, entries: List<ToolLockEntry>): List<LockMerge> {
        val barrier = CyclicBarrier(entries.size)
        val pool = Executors.newFixedThreadPool(entries.size)
        try {
            val futures = entries.map { toRecord ->
                pool.submit<LockMerge> {
                    barrier.await(10, TimeUnit.SECONDS)
                    ToolCatalogueFile.mergeLockEntry(lockPath, toRecord)
                }
            }
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun loadedEntries(lockPath: Path): List<ToolLockEntry> =
        assertInstanceOf<LockLoad.Loaded>(ToolCatalogueFile.loadLock(lockPath)).lock.entries

    @Test
    fun `two writers merging different keys under a barrier keep both entries`() {
        val lockPath = temp.resolve("tool-lock.json")
        val first = entry("tool-a", "sha256:aaaa")
        val second = entry("tool-b", "sha256:bbbb")

        val results = mergedOnBarrier(lockPath, listOf(first, second))

        assertTrue(results.all { it is LockMerge.Written }, "every independent key must be written: $results")
        assertEquals(setOf(first, second), loadedEntries(lockPath).toSet())
    }

    @Test
    fun `two writers merging the same key keep the standing entry and detect the conflict`() {
        val lockPath = temp.resolve("tool-lock.json")
        val first = entry("probe", "sha256:first")
        val second = entry("probe", "sha256:second")

        val results = mergedOnBarrier(lockPath, listOf(first, second))

        val written = results.filterIsInstance<LockMerge.Written>()
        val conflicts = results.filterIsInstance<LockMerge.Conflict>()
        assertEquals(1, written.size, "exactly one receipt may stand for the key: $results")
        assertEquals(1, conflicts.size, "the other writer must see the conflict: $results")
        val standing = loadedEntries(lockPath).single()
        assertEquals(written.single().lock.entries.single(), standing)
        assertEquals(standing, conflicts.single().existing)
    }

    @Test
    fun `merging the identical entry twice writes once and then finds it present`() {
        val lockPath = temp.resolve("tool-lock.json")
        val only = entry("probe", "sha256:only")

        val first = ToolCatalogueFile.mergeLockEntry(lockPath, only)
        val second = ToolCatalogueFile.mergeLockEntry(lockPath, only)

        assertInstanceOf<LockMerge.Written>(first)
        assertEquals(LockMerge.AlreadyPresent, second)
        assertEquals(listOf(only), loadedEntries(lockPath))
    }

    @Test
    fun `a lock that cannot be excluded fails the merge and keeps the previous lock`() {
        val lockPath = temp.resolve("tool-lock.json")
        val standing = entry("other", "sha256:other")
        ToolCatalogueFile.writeLock(lockPath, ToolLock(entries = listOf(standing)))
        val before = Files.readString(lockPath)
        Files.createDirectories(lockPath.resolveSibling(lockPath.fileName.toString() + ".lock"))

        val result = ToolCatalogueFile.mergeLockEntry(lockPath, entry("probe", "sha256:probe"))

        assertInstanceOf<LockMerge.Failed>(result)
        assertEquals(before, Files.readString(lockPath))
        assertEquals(listOf(standing), loadedEntries(lockPath))
    }
}
