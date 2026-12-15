package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolLock
import dev.rubentxu.pipeline.v2.domain.tool.ToolLockEntry
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import java.nio.file.Files
import java.nio.file.Path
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
}
