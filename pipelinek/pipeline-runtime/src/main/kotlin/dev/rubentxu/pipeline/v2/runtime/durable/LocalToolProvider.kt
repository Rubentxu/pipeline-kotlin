package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.tooling.InstalledToolReader
import dev.rubentxu.pipeline.v2.tooling.ToolingConfiguration
import java.nio.file.Path

/**
 * The provider over tool releases already installed on this machine.
 *
 * Reading and verification live in [InstalledToolReader], the one place
 * that states the installation layout: this class only binds that reader
 * to a configured root, so a release is verified identically whichever
 * provider hands it to a scope. The provider installs nothing and calls
 * nothing remote: an installation is a fact a human or another tool put
 * on this machine beforehand.
 *
 * Handles are closed references, not ownership: closing one ends the scope
 * that held it and deletes nothing, because the installation is shared by
 * every scope that activates it.
 */
class LocalToolProvider(root: Path?) : ToolProvider {

    private val reader = InstalledToolReader(root)

    /**
     * Acquires [requirement] if a verified local installation satisfies it.
     *
     * On [ToolAcquisition.Acquired] the caller owns the handle and must
     * close it when the scope that acquired it ends, on every path out of
     * that scope. On [ToolAcquisition.Refused] nothing was acquired and
     * nothing needs closing.
     */
    override fun acquire(requirement: ToolRequirement): ToolAcquisition = reader.acquire(requirement)

    companion object {

        /** The provider over the installations this machine configuration names, if any. */
        fun fromEnvironment(): LocalToolProvider =
            LocalToolProvider(ToolingConfiguration.installedRoot())
    }
}

/**
 * The provider a run uses when its caller names none.
 *
 * A configured catalogue selects the installing provider, because a
 * catalogue is an operator asking for missing releases to be obtained;
 * without one, the answer is the local reader over the same root, exactly
 * as before catalogues existed. The choice reads configuration only: it
 * never probes the network or the installer.
 */
internal fun configuredToolProvider(): ToolProvider =
    if (ToolingConfiguration.cataloguePath() != null) {
        dev.rubentxu.pipeline.v2.tooling.MiseToolProvider.fromEnvironment()
    } else {
        LocalToolProvider.fromEnvironment()
    }
