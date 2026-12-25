package dev.rubentxu.pipeline.v2.release

import org.junit.jupiter.api.Assertions.assertEquals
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
     * An entry that authorizes removals has to name the versions whose history answers for
     * them: an entry that names no version, a removal none of the versions it names carried,
     * or a module the compatibility gate compares whose named versions publish no observable
     * `.api` dump is a failure and not a skip. A guess would not be a measurement, and a
     * removal the history cannot answer for is not a measured removal. A version is observable
     * through its own tag or, when its train closed without one, through the candidate tags of
     * that same version. A module that publishes no `.api` dump is exempt only when it is named
     * in [MODULES_WITHOUT_BASELINE]: the gate compares no surface there, and the entry records
     * vocabulary rather than dump keys. An entry whose module is neither a published surface
     * nor named in that list is a failure.
     */
    @Test
    fun `every authorized removal existed in at least one published version it names`() {
        val ledger = PublishedContractLedgerCodec.decode(Files.readString(ledgerPath()))
        val repository = repositoryRoot()
        val listing = runGit(repository, "tag", "-l", "v*")
        assumeTrue(listing != null && listing.exitCode == 0, "git is not available to read the release tags")
        val tags = checkNotNull(listing).output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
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

        val modulesWithDump = ledger.entries.map { it.module }.distinct()
            .filter { module -> Files.isRegularFile(repository.resolve("pipelinek/$module/api/$module.api")) }
            .toSet()
        val violations = removalViolations(
            ledger.entries,
            tags,
            modulesWithDump,
            MODULES_WITHOUT_BASELINE,
        ) { tag, module -> surfaceOf(tag, module) }

        assertTrue(
            violations.isEmpty(),
            "authorized removals the published history does not account for:\n" + violations.joinToString("\n"),
        )
    }

    @Test
    fun `the guard fails an entry that authorizes a removal without a version its history can observe`() {
        val removal = "dev/example/Foo#bar()V"
        val surface = PublishedApiSurfaceReader.read(
            "public final class dev/example/Foo {\n\tpublic final fun bar ()V\n}\n",
        )
        val tags = setOf("v1.0.0", "v1.1.0-rc1")
        val surfaces = mapOf("v1.0.0" to surface, "v1.1.0-rc1" to surface)

        val noVersion = ledgerEntry(versions = emptyList(), removals = listOf(removal))
        val unobservableVersion = ledgerEntry(versions = listOf("9.9.9"), removals = listOf(removal))
        val missingRemoval = ledgerEntry(versions = listOf("1.0.0"), removals = listOf("dev/example/Foo#gone()V"))
        val carriedRemoval = ledgerEntry(versions = listOf("1.0.0"), removals = listOf(removal))
        val candidateTagged = ledgerEntry(versions = listOf("1.1.0"), removals = listOf(removal))
        val uncomparedModule = ledgerEntry(
            module = "pipeline-application",
            versions = listOf("1.0.0"),
            removals = listOf("isolated"),
        )
        val unknownModule = ledgerEntry(
            module = "pipeline-nonexistent",
            versions = listOf("1.0.0"),
            removals = listOf("dev/example/Gone"),
        )

        val violations = removalViolations(
            listOf(
                noVersion,
                unobservableVersion,
                missingRemoval,
                carriedRemoval,
                candidateTagged,
                uncomparedModule,
                unknownModule,
            ),
            tags,
            setOf("pipeline-domain"),
            MODULES_WITHOUT_BASELINE,
        ) { tag, _ -> surfaces[tag] }

        assertEquals(4, violations.size, "the guard judged the synthetic entries as: $violations")
        assertTrue(violations[0].contains("names no published version"), violations[0])
        assertTrue(violations[1].contains("observable .api dump"), violations[1])
        assertTrue(violations[2].contains("no published version it names carries it"), violations[2])
        assertTrue(violations[3].contains("publishes no .api dump"), violations[3])
    }

    /**
     * One sentence per authorized removal [entries] cannot account for in the published
     * history [tags].
     *
     * [surfaceOf] answers the surface a tag published for a module, or null when that tag
     * publishes no `.api` dump for it; [modulesWithDump] names the modules whose surface the
     * compatibility gate compares, and [modulesWithoutBaseline] is the explicit list of modules
     * that publish no `.api` dump and are therefore exempt.
     */
    private fun removalViolations(
        entries: List<PublishedContractExceptionEntry>,
        tags: Set<String>,
        modulesWithDump: Set<String>,
        modulesWithoutBaseline: Set<String>,
        surfaceOf: (tag: String, module: String) -> PublishedApiSurface?,
    ): List<String> {
        val violations = ArrayList<String>()
        for (entry in entries) {
            if (entry.authorizedRemovals.isEmpty()) continue
            if (entry.appliesToVersions.isEmpty()) {
                violations += "${entry.module} ${entry.sha.take(12)} authorizes " +
                    "${entry.authorizedRemovals.size} removal(s) and names no published version"
                continue
            }
            if (entry.module in modulesWithoutBaseline) continue
            if (entry.module !in modulesWithDump) {
                violations += "${entry.module} ${entry.sha.take(12)} authorizes " +
                    "${entry.authorizedRemovals.size} removal(s) for a module that publishes no .api " +
                    "dump and is not declared as a module the gate does not compare"
                continue
            }
            val observable = entry.appliesToVersions
                .flatMap { version -> observableTagsOf(version, tags) }
                .mapNotNull { tag -> surfaceOf(tag, entry.module)?.let { surface -> tag to surface } }
            for (removal in entry.authorizedRemovals) {
                if (observable.isEmpty()) {
                    violations += "${entry.module} ${entry.sha.take(12)} names '$removal' for " +
                        "${entry.appliesToVersions}, and none of those versions has an observable .api dump"
                } else if (observable.none { (_, surface) -> surfaceCarries(surface, removal) }) {
                    violations += "${entry.module} ${entry.sha.take(12)} names '$removal' for " +
                        "${entry.appliesToVersions}, and no published version it names carries it"
                }
            }
        }
        return violations
    }

    /**
     * The tags that make [version] observable in this clone.
     *
     * A version is tagged with its own name when its train closed, and with a candidate
     * suffix while the train stayed open; either is the history of that version, and the
     * versions an entry names are measured against what those tags published.
     */
    private fun observableTagsOf(version: String, tags: Set<String>): List<String> {
        val exact = "v$version"
        if (exact in tags) return listOf(exact)
        return tags.filter { tag -> tag.startsWith("$exact-") }.sorted()
    }

    /** An entry of the ledger for the synthetic rows of the guard. */
    private fun ledgerEntry(
        module: String = "pipeline-domain",
        versions: List<String> = listOf("1.0.0"),
        removals: List<String> = emptyList(),
    ) = PublishedContractExceptionEntry(
        module = module,
        sha = "0123456789abcdef0123456789abcdef01234567",
        surface = "one declaration of $module",
        change = "the declaration was withdrawn",
        permittingMaturity = "EXPERIMENTAL",
        reasoning = listOf("the row exercises the guard"),
        removalBoundary = "the named versions",
        appliesToVersions = versions,
        authorizedRemovals = removals,
        evidence = "measured for the guard",
    )

    private companion object {
        /**
         * Modules that publish no `.api` dump, so the compatibility gate never compares them.
         *
         * The list is explicit and not derived from the ledger: a module an entry names that is
         * neither a published baseline nor here is a failure of the guard.
         */
        val MODULES_WITHOUT_BASELINE: Set<String> = setOf("pipeline-application")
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
