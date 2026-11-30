package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.StashImportOutcome
import dev.rubentxu.pipeline.v2.runtime.StashImportRefusalKind
import dev.rubentxu.pipeline.v2.runtime.StashImporter
import java.nio.file.Path

/**
 * Places the stashes the run was started with in its stash store, or refuses the run.
 *
 * It runs once the run has its identity and BEFORE its launch receipt is printed, so a
 * caller that reads the receipt — the local service answers a start with it — knows the
 * stashes are verified and placed, and every `unstash` of the run finds them: no step can
 * observe a stash half imported. A refusal prints the directory and the fact that stopped
 * it and refuses the whole run before it has a receipt; nothing of the import stays behind.
 */
internal fun importStashesForRun(config: CliFlags, controlDirRoot: Path, runId: String) {
    if (config.stashImports.isEmpty()) return
    val directories = config.stashImports.map { Path.of(it).toAbsolutePath().normalize() }
    when (val outcome = StashImporter(controlDirRoot, runId).import(directories)) {
        is StashImportOutcome.Imported -> Unit
        is StashImportOutcome.Refused -> {
            System.err.println("Error: cannot import the stash at ${outcome.directory}: ${outcome.reason}")
            throw CommandRefused(exitOf(outcome))
        }
    }
}

private fun exitOf(refusal: StashImportOutcome.Refused): CliExit {
    val message = "the stash import was refused"
    return when (refusal.kind) {
        StashImportRefusalKind.INTEGRITY -> CliExit.IntegrityViolation(message = message)
        StashImportRefusalKind.IO -> CliExit.RuntimeNotAvailable(message = message)
        StashImportRefusalKind.INVALID, StashImportRefusalKind.COLLISION -> CliExit.InvalidArgument(message = message)
    }
}
