package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The selection decision at its own seam, over already-read facts and no infrastructure.
 *
 * The claim under trial is the judgement the adapter used to make inline: a
 * missing directory and an empty match skip only when the policy allows
 * missing reports, an entry that cannot be captured refuses before absence is
 * considered — so an allowed empty report and an unpublishable tree never
 * answer alike — and the ceilings refuse whole, count first and then each file
 * in match order, with a size that could not be read refusing as infrastructure
 * only when no earlier refusal already stood.
 */
class ReportSelectionTest {

    private fun policy(
        allowMissing: Boolean = false,
        limits: PublishHtmlLimits = PublishHtmlLimits(maxFiles = 10, maxFileBytes = 100, maxTotalBytes = 1_000),
    ): ReportSelection.Policy = ReportSelection.Policy(
        allowMissing = allowMissing,
        limits = limits,
        reportDir = REPORT_DIR,
        reportFiles = REPORT_FILES,
    )

    private fun matched(name: String, bytes: Long): ReportSelection.MatchedFile = ReportSelection.MatchedFile(
        path = Path.of(REPORT_DIR, name),
        isSymbolicLink = false,
        size = ReportSelection.FileSize.Read(bytes),
    )

    private fun present(
        matched: List<ReportSelection.MatchedFile> = emptyList(),
        unpublishable: List<ReportSelection.UnpublishableEntry> = emptyList(),
    ): ReportSelection.DirectoryFacts.Present = ReportSelection.DirectoryFacts.Present(
        matched = matched,
        unpublishable = unpublishable,
    )

    private fun unpublishable(name: String, kind: String = "symlink"): ReportSelection.UnpublishableEntry =
        ReportSelection.UnpublishableEntry(path = Path.of(REPORT_DIR, name), kind = kind)

    @Test
    fun `a missing directory skips when missing is allowed and refuses when it is not`() {
        assertEquals(
            ReportSelection.Decision.Skip(PublishHtmlSkipReason.DIRECTORY_MISSING),
            ReportSelection.decide(ReportSelection.DirectoryFacts.Missing, policy(allowMissing = true)),
        )
        assertEquals(
            ReportSelection.Decision.Reject(
                message = "reportDir 'report' does not exist",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(ReportSelection.DirectoryFacts.Missing, policy(allowMissing = false)),
        )
    }

    @Test
    fun `an empty match skips when missing is allowed and refuses when it is not`() {
        assertEquals(
            ReportSelection.Decision.Skip(PublishHtmlSkipReason.NO_FILES_MATCHED),
            ReportSelection.decide(present(), policy(allowMissing = true)),
        )
        assertEquals(
            ReportSelection.Decision.Reject(
                message = "reportFiles glob '**/*.html' matched no files under 'report'",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(present(), policy(allowMissing = false)),
        )
    }

    @Test
    fun `an allowed empty report is told apart from a tree holding an entry that cannot be captured`() {
        val facts = present(unpublishable = listOf(unpublishable("broken.html")))

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "reportDir 'report' contains symlink at 'report/broken.html'; " +
                    "publishHTML captures regular files and refuses a report tree that holds an entry it cannot capture",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(facts, policy(allowMissing = true)),
            "an entry that cannot be captured is not an absence, so allowMissing does not skip it",
        )
    }

    @Test
    fun `an unpublishable entry refuses before the count ceiling is considered`() {
        val facts = present(
            matched = listOf(matched("a.html", 1), matched("b.html", 1)),
            unpublishable = listOf(unpublishable("broken.html")),
        )

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "reportDir 'report' contains symlink at 'report/broken.html'; " +
                    "publishHTML captures regular files and refuses a report tree that holds an entry it cannot capture",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(
                facts,
                policy(limits = PublishHtmlLimits(maxFiles = 1, maxFileBytes = 100, maxTotalBytes = 1_000)),
            ),
        )
    }

    @Test
    fun `several unpublishable entries are named by the first with the rest counted`() {
        val facts = present(
            unpublishable = listOf(
                unpublishable("a-link.html"),
                unpublishable("b-link.html"),
                unpublishable("c-link.html"),
            ),
        )

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "reportDir 'report' contains symlink at 'report/a-link.html' and 2 more; " +
                    "publishHTML captures regular files and refuses a report tree that holds an entry it cannot capture",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(facts, policy()),
        )
    }

    @Test
    fun `a match over the file count refuses whole and one at the exact count is selected`() {
        val three = listOf(matched("a.html", 1), matched("b.html", 1), matched("c.html", 1))
        val limits = PublishHtmlLimits(maxFiles = 2, maxFileBytes = 100, maxTotalBytes = 1_000)

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "the report matches 3 files, over the limit of 2 per publication",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(present(matched = three), policy(limits = limits)),
        )
        assertEquals(
            ReportSelection.Decision.Select(listOf(Path.of(REPORT_DIR, "a.html"), Path.of(REPORT_DIR, "b.html"))),
            ReportSelection.decide(present(matched = three.take(2)), policy(limits = limits)),
        )
    }

    @Test
    fun `the count ceiling refuses before a matched symlink is considered`() {
        val linked = ReportSelection.MatchedFile(
            path = Path.of(REPORT_DIR, "alias.html"),
            isSymbolicLink = true,
            size = ReportSelection.FileSize.Read(1),
        )
        val facts = present(matched = listOf(matched("a.html", 1), linked))

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "the report matches 2 files, over the limit of 1 per publication",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(
                facts,
                policy(limits = PublishHtmlLimits(maxFiles = 1, maxFileBytes = 100, maxTotalBytes = 1_000)),
            ),
        )
    }

    @Test
    fun `a matched symlink refuses with its path`() {
        val linked = ReportSelection.MatchedFile(
            path = Path.of(REPORT_DIR, "alias.css"),
            isSymbolicLink = true,
            size = ReportSelection.FileSize.Read(1),
        )

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "reportDir contains symlink at 'report/alias.css'; refusing for safety",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(present(matched = listOf(linked)), policy()),
        )
    }

    @Test
    fun `a file over the per-file ceiling refuses and one at the exact ceiling is selected`() {
        val limits = PublishHtmlLimits(maxFiles = 10, maxFileBytes = 10, maxTotalBytes = 1_000)

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "'report/a.html' holds 11 bytes, over the limit of 10 per file",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(present(matched = listOf(matched("a.html", 11))), policy(limits = limits)),
        )
        assertEquals(
            ReportSelection.Decision.Select(listOf(Path.of(REPORT_DIR, "a.html"))),
            ReportSelection.decide(present(matched = listOf(matched("a.html", 10))), policy(limits = limits)),
        )
    }

    @Test
    fun `a report over the total ceiling refuses and one at the exact total is selected`() {
        val limits = PublishHtmlLimits(maxFiles = 10, maxFileBytes = 100, maxTotalBytes = 20)
        val twentyFive = listOf(matched("a.html", 15), matched("b.html", 10))
        val twenty = listOf(matched("a.html", 10), matched("b.html", 10))

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "the report holds more than 20 bytes in total, over the limit per publication",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(present(matched = twentyFive), policy(limits = limits)),
        )
        assertEquals(
            ReportSelection.Decision.Select(
                listOf(Path.of(REPORT_DIR, "a.html"), Path.of(REPORT_DIR, "b.html")),
            ),
            ReportSelection.decide(present(matched = twenty), policy(limits = limits)),
        )
    }

    @Test
    fun `one byte beyond the largest total is refused even when both files fit individually`() {
        val limits = PublishHtmlLimits(maxFiles = 2, maxFileBytes = Long.MAX_VALUE, maxTotalBytes = Long.MAX_VALUE)
        val policy = policy(limits = limits)
        val exact = listOf(matched("a.html", Long.MAX_VALUE - 1), matched("b.html", 1))
        val over = listOf(matched("a.html", Long.MAX_VALUE - 1), matched("b.html", 2))

        assertEquals(
            ReportSelection.Decision.Select(exact.map { it.path }),
            ReportSelection.decide(present(matched = exact), policy),
        )
        assertEquals(
            ReportSelection.Decision.Reject(
                message = "the report holds more than ${Long.MAX_VALUE} bytes in total, over the limit per publication",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(present(matched = over), policy),
        )
    }

    @Test
    fun `a size that could not be read refuses as infrastructure`() {
        val unreadable = ReportSelection.MatchedFile(
            path = Path.of(REPORT_DIR, "a.html"),
            isSymbolicLink = false,
            size = ReportSelection.FileSize.Unreadable("boom"),
        )

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "report files cannot be read: boom",
                kind = FailureKind.INFRASTRUCTURE,
            ),
            ReportSelection.decide(present(matched = listOf(unreadable)), policy()),
        )
    }

    @Test
    fun `an earlier total refusal stands before a later unreadable size`() {
        val unreadable = ReportSelection.MatchedFile(
            path = Path.of(REPORT_DIR, "b.html"),
            isSymbolicLink = false,
            size = ReportSelection.FileSize.Unreadable("boom"),
        )
        val facts = present(matched = listOf(matched("a.html", 25), unreadable))

        assertEquals(
            ReportSelection.Decision.Reject(
                message = "the report holds more than 20 bytes in total, over the limit per publication",
                kind = FailureKind.SCRIPT,
            ),
            ReportSelection.decide(
                facts,
                policy(limits = PublishHtmlLimits(maxFiles = 10, maxFileBytes = 100, maxTotalBytes = 20)),
            ),
        )
    }

    @Test
    fun `a selection inside every ceiling hands the matched paths in match order to the capture`() {
        val matched = listOf(matched("b.html", 3), matched("a.html", 4), matched("c.html", 5))

        assertEquals(
            ReportSelection.Decision.Select(matched.map { it.path }),
            ReportSelection.decide(present(matched = matched), policy()),
        )
    }

    private companion object {
        const val REPORT_DIR = "report"
        const val REPORT_FILES = "**/*.html"
    }
}
