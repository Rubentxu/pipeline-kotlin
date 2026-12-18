package dev.rubentxu.pipeline.v2.release

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The exception ledger of THIS repository decodes with the strict codec the gate uses.
 *
 * A ledger edit that the codec cannot read would surface only when the
 * compatibility comparison runs against a published release, long after the
 * change merged. This witness reads the real file at the path the build
 * handed over, so the document it decodes is the one the build declares as an
 * input of this lane.
 */
class PublishedContractLedgerFileTest {

    @Test
    fun `the ledger of the repository decodes and every entry names what it authorizes`() {
        val ledger = PublishedContractLedgerCodec.decode(Files.readString(ledgerPath()))

        assertTrue(ledger.entries.isNotEmpty(), "the ledger decoded to no entry at all")
        val blank = ledger.entries.filter { it.module.isBlank() || it.sha.isBlank() }
        assertTrue(blank.isEmpty(), "entries that name no module or no commit: $blank")
    }

    /**
     * Every authorized removal names a declaration or member that at least one published
     * version it names actually carried.
     *
     * The ledger approves a removal against the versions `applies_to_versions` names. An
     * approval whose key appears in none of those versions' published surfaces approves the
     * retirement of something no consumer of those versions could have compiled against. The
     * test reads each named tag's rendered `.api` — the same rendering the compatibility gate
     * compares — and asks its surface whether it carries the key.
     *
     * A removal whose named versions have no observable tag or no `.api` dump is not judged:
     * the history cannot answer for it, and a guess would not be a measurement.
     */
    @Test
    fun `every authorized removal existed in at least one published version it names`() {
        val ledger = PublishedContractLedgerCodec.decode(Files.readString(ledgerPath()))
        val repository = repositoryRoot()
        val listing = runGit(repository, "tag", "-l", "v*")
        assumeTrue(listing != null && listing.exitCode == 0, "git is not available to read the release tags")
        val tags = listing!!.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        assumeTrue(tags.isNotEmpty(), "the release tags are not available in this clone")

        val trees = HashMap<String, List<String>>()
        val surfaces = HashMap<Pair<String, String>, PublishedApiSurface?>()
        val missing = HashSet<Pair<String, String>>()

        fun filesOf(tag: String): List<String> =
            trees.getOrPut(tag) {
                val result = runGit(repository, "ls-tree", "-r", "--name-only", tag)
                if (result == null || result.exitCode != 0) emptyList() else result.output.lines()
            }

        fun surfaceOf(tag: String, module: String): PublishedApiSurface? {
            val key = tag to module
            if (key in missing) return null
            if (!surfaces.containsKey(key)) {
                val suffix = "/" + module + "/api/" + module + ".api"
                val path = filesOf(tag).firstOrNull { it.endsWith(suffix) }
                val dump = if (path == null) {
                    null
                } else {
                    val result = runGit(repository, "show", tag + ":" + path)
                    if (result == null || result.exitCode != 0) null else result.output
                }
                if (dump == null) {
                    missing.add(key)
                } else {
                    surfaces[key] = PublishedApiSurfaceReader.read(dump)
                }
            }
            return surfaces[key]
        }

        val failures = ArrayList<String>()
        var judged = 0
        for (entry in ledger.entries) {
            for (removal in entry.authorizedRemovals) {
                val observable = entry.appliesToVersions
                    .asSequence()
                    .map { version -> "v" + version }
                    .filter { tag -> tag in tags }
                    .mapNotNull { tag -> surfaceOf(tag, entry.module)?.let { surface -> tag to surface } }
                    .toList()
                if (observable.isEmpty()) continue
                judged += 1
                if (observable.none { (_, surface) -> surfaceCarries(surface, removal) }) {
                    failures += "${entry.module} ${entry.sha.take(12)} names '$removal' for " +
                        "${entry.appliesToVersions}, and no published version it names carries it"
                }
            }
        }

        assumeTrue(judged > 0, "no published surface is observable in this clone")
        assertTrue(
            failures.isEmpty(),
            "authorized removals no named published version carries:\n" + failures.joinToString("\n"),
        )
    }

    /** The root of the repository, read from the path of its ledger. */
    private fun repositoryRoot(): Path = ledgerPath().toAbsolutePath().parent.parent.parent

    /** The exit code and the combined output of a git command, or null when git cannot start. */
    private data class GitResult(val exitCode: Int, val output: String)

    private fun runGit(root: Path, vararg args: String): GitResult? = try {
        val process = ProcessBuilder(listOf("git", "-C", root.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { reader -> reader.readText() }
        GitResult(process.waitFor(), output)
    } catch (_: IOException) {
        null
    }

    /**
     * Whether [surface] carries [removal], named as the ledger names it: a declaration name,
     * or `<declaration>#<member>` with the member in the artifact's rendered key.
     */
    private fun surfaceCarries(surface: PublishedApiSurface, removal: String): Boolean {
        val separator = removal.indexOf('#')
        if (separator < 0) return removal in surface
        val declaration = removal.substring(0, separator)
        val member = removal.substring(separator + 1)
        return surface.membersOf(declaration).any { line -> PublishedApiSurfaceReader.memberKeyOf(line) == member }
    }

    private fun ledgerPath() = Paths.get(
        System.getProperty("pipeline.publishedContractLedger")
            ?: error(
                "the test needs the ledger of the repository, and the build did not hand it " +
                    "over. A witness that cannot find the document it is about proves nothing.",
            ),
    )
}
