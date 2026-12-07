package dev.rubentxu.pipeline.v2.artefacts.local

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Bounded selection guarantees for [AntStyleGlob.matchBounded].
 *
 * The guarantee: an exact budget is accepted whole and sorted, while an excess
 * stops the directory traversal at the first matching file beyond the limit
 * instead of materialising the entire matching list first.
 */
class AntStyleGlobBoundedTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `selection at the exact file budget returns the complete sorted set`() {
        val root = Files.createDirectories(tempDir.resolve("exact"))
        Files.writeString(root.resolve("c.html"), "c")
        Files.writeString(root.resolve("a.html"), "a")
        Files.writeString(root.resolve("b.html"), "b")
        Files.writeString(root.resolve("ignored.txt"), "x")

        val matched = AntStyleGlob("*.html").matchBounded(
            root = root,
            excludes = emptyList(),
            defaultExcludes = true,
            maxFiles = 3,
        )

        assertEquals(listOf("a.html", "b.html", "c.html"), matched.map { it.fileName.toString() })
    }

    @Test
    fun `selection stops traversal at the first excess without visiting remaining files`() {
        val root = Files.createDirectories(tempDir.resolve("excess"))
        repeat(60) { index ->
            Files.writeString(root.resolve("file-%02d.html".format(Locale.ROOT, index)), "body")
        }
        var visited = 0

        val thrown = assertThrows(GlobSelectionLimitExceeded::class.java) {
            AntStyleGlob("*.html").matchBounded(
                root = root,
                excludes = emptyList(),
                defaultExcludes = true,
                maxFiles = 2,
            ) {
                visited++
            }
        }

        assertEquals(2, thrown.maxFiles)
        assertTrue(
            visited <= 4,
            "traversal must stop on the 3rd matching file (root + 3 files = 4 visits), visited=$visited",
        )
    }

    @Test
    fun `zero limit allows empty selection and stops on the first matching file`() {
        val root = Files.createDirectories(tempDir.resolve("zero"))
        repeat(20) { index ->
            Files.writeString(root.resolve("note-$index.txt"), "text")
        }
        assertEquals(
            emptyList<Path>(),
            AntStyleGlob("*.html").matchBounded(root, emptyList(), true, 0),
        )

        Files.writeString(root.resolve("one.html"), "html")
        var visited = 0
        val thrown = assertThrows(GlobSelectionLimitExceeded::class.java) {
            AntStyleGlob("*.html").matchBounded(root, emptyList(), true, 0) {
                visited++
            }
        }
        assertEquals(0, thrown.maxFiles)
        assertTrue(visited < 22, "traversal must stop before reading all 22 entries, visited=$visited")
    }

    @Test
    fun `negative maxFiles is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            AntStyleGlob("*.html").matchBounded(tempDir, emptyList(), true, -1)
        }
    }

    @Test
    fun `nested directory paths match and non-posix separators normalise before matching`() {
        val root = Files.createDirectories(tempDir.resolve("nested"))
        val sub = Files.createDirectories(root.resolve("sub/deep"))
        Files.writeString(sub.resolve("index.html"), "html")

        val glob = AntStyleGlob("sub/**/*.html")
        val matched = glob.matchBounded(root, emptyList(), true, 1)
        assertEquals(listOf("index.html"), matched.map { it.fileName.toString() })

        val includes = listOf(AntGlobPattern("sub/**/*.html"))
        val excludes = listOf(AntGlobPattern("sub/secret/**"))
        assertTrue(glob.matchesNormalized("sub\\deep\\index.html", includes, excludes, '\\'))
        assertFalse(glob.matchesNormalized("sub\\secret\\index.html", includes, excludes, '\\'))
    }
}
