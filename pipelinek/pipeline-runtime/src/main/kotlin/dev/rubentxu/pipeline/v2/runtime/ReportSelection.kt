package dev.rubentxu.pipeline.v2.runtime

import dev.rubentxu.pipeline.v2.domain.FailureKind
import java.nio.file.Path

/**
 * The selection decision of one publication: whether the already-read facts of
 * the report directory may be captured, must be skipped, or must be refused.
 *
 * The adapter reads the facts — the glob match, the size answer of every matched
 * file, and the entries no capture can take — and this object judges them under
 * the request policy. It performs no effect: the caller emits the skip event,
 * the refusal, or the capture the decision names. Keeping the judgement apart
 * from the reading is what lets an empty-but-allowed report be told apart from
 * a tree holding an entry that cannot be captured: both are inputs here, and
 * only the second refuses before absence is ever considered.
 */
internal object ReportSelection {

    /** What the adapter has already read about the report directory, in the only two shapes it can take. */
    sealed interface DirectoryFacts {

        /** The directory does not exist: nothing was matched or walked under it. */
        object Missing : DirectoryFacts

        /** The directory exists: the files the glob matched and the entries no capture can take. */
        data class Present(
            val matched: List<MatchedFile>,
            val unpublishable: List<UnpublishableEntry>,
        ) : DirectoryFacts
    }

    /** One matched file as already read: where it is, whether it is a link, and what reading its size answered. */
    data class MatchedFile(
        val path: Path,
        val isSymbolicLink: Boolean,
        val size: FileSize,
    )

    /** The answer of reading one matched file's size, carried with the file so the refusal order survives. */
    sealed interface FileSize {

        /** The size was read. */
        data class Read(val bytes: Long) : FileSize

        /** The size could not be read; the failure's message travels with the fact. */
        data class Unreadable(val message: String?) : FileSize
    }

    /** One entry of the tree that the publication cannot capture, and what it is. */
    data class UnpublishableEntry(
        val path: Path,
        val kind: String,
    )

    /** The request being judged: whether absence may skip, the ceilings, and the names the reasons cite. */
    data class Policy(
        val allowMissing: Boolean,
        val limits: PublishHtmlLimits,
        val reportDir: String,
        val reportFiles: String,
    )

    /** The decision: the caller performs the skip, the refusal, or the capture. */
    sealed interface Decision {

        /** Nothing is captured because an allowed absence was found. */
        data class Skip(val reason: PublishHtmlSkipReason) : Decision

        /** Nothing is captured, and the reason and its kind say why. */
        data class Reject(val message: String, val kind: FailureKind) : Decision

        /** These files, and only these, are handed to the capture. */
        data class Select(val matched: List<Path>) : Decision
    }

    /**
     * Judges [facts] under [policy].
     *
     * The order is the publication's own: an entry that cannot be captured
     * refuses before absence is considered, because it is not an absence; an
     * empty match then skips only when the policy allows missing reports; and
     * the ceilings refuse whole — count first, then each file in match order,
     * so the first ceiling a file breaks is the reason named.
     */
    fun decide(facts: DirectoryFacts, policy: Policy): Decision = when (facts) {
        DirectoryFacts.Missing ->
            if (policy.allowMissing) {
                Decision.Skip(PublishHtmlSkipReason.DIRECTORY_MISSING)
            } else {
                Decision.Reject(
                    message = "reportDir '${policy.reportDir}' does not exist",
                    kind = FailureKind.SCRIPT,
                )
            }

        is DirectoryFacts.Present -> decidePresent(facts, policy)
    }

    private fun decidePresent(facts: DirectoryFacts.Present, policy: Policy): Decision {
        unpublishableRefusal(facts.unpublishable, policy)?.let { refusal ->
            return Decision.Reject(message = refusal, kind = FailureKind.SCRIPT)
        }
        if (facts.matched.isEmpty()) {
            return if (policy.allowMissing) {
                Decision.Skip(PublishHtmlSkipReason.NO_FILES_MATCHED)
            } else {
                Decision.Reject(
                    message = "reportFiles glob '${policy.reportFiles}' matched no files under '${policy.reportDir}'",
                    kind = FailureKind.SCRIPT,
                )
            }
        }
        publishLimitRefusal(facts.matched, policy)?.let { refusal ->
            return refusal
        }
        return Decision.Select(facts.matched.map { it.path })
    }

    /**
     * The refusal that names the entry the publication cannot capture, or null
     * when every entry of the tree can be captured.
     *
     * The cause travels with the entry: a reader who is told that a symlink was
     * refused knows which tree to fix, and one who is told only that the report
     * failed has to go and look for it.
     */
    private fun unpublishableRefusal(unpublishable: List<UnpublishableEntry>, policy: Policy): String? {
        if (unpublishable.isEmpty()) return null
        val first = unpublishable.first()
        val more = if (unpublishable.size > 1) " and ${unpublishable.size - 1} more" else ""
        return "reportDir '${policy.reportDir}' contains ${first.kind} at '${first.path}'$more; " +
            "publishHTML captures regular files and refuses a report tree that holds an entry it cannot capture"
    }

    /**
     * The decision this match earns under the ceilings, or null when it may be
     * captured: a symbolic link carries bytes from wherever it points, and a
     * publication has a ceiling on how many files and bytes it holds, so a
     * runaway directory is refused instead of captured.
     */
    private fun publishLimitRefusal(matched: List<MatchedFile>, policy: Policy): Decision.Reject? {
        val limits = policy.limits
        if (matched.size > limits.maxFiles) {
            return Decision.Reject(
                message = "the report matches ${matched.size} files, over the limit of ${limits.maxFiles} per publication",
                kind = FailureKind.SCRIPT,
            )
        }
        var total = 0L
        for (file in matched) {
            if (file.isSymbolicLink) {
                return Decision.Reject(
                    message = "reportDir contains symlink at '${file.path}'; refusing for safety",
                    kind = FailureKind.SCRIPT,
                )
            }
            val size = when (val read = file.size) {
                is FileSize.Read -> read.bytes
                is FileSize.Unreadable -> return Decision.Reject(
                    message = "report files cannot be read: ${read.message}",
                    kind = FailureKind.INFRASTRUCTURE,
                )
            }
            if (size > limits.maxFileBytes) {
                return Decision.Reject(
                    message = "'${file.path}' holds $size bytes, over the limit of ${limits.maxFileBytes} per file",
                    kind = FailureKind.SCRIPT,
                )
            }
            if (size > limits.maxTotalBytes - total) {
                return Decision.Reject(
                    message = "the report holds more than ${limits.maxTotalBytes} bytes in total, " +
                        "over the limit per publication",
                    kind = FailureKind.SCRIPT,
                )
            }
            total += size
        }
        return null
    }
}
