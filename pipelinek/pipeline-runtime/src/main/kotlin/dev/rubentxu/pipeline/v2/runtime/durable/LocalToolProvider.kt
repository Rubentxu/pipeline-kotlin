package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.tooling.ToolingConfiguration
import dev.rubentxu.pipeline.v2.tooling.ToolingInstaller
import dev.rubentxu.pipeline.v2.tooling.ToolingMode
import dev.rubentxu.pipeline.v2.tooling.ToolingOptions
import java.nio.file.Path

/**
 * The provider over tool releases already installed on this machine.
 *
 * Reading and verification live behind [ToolingInstaller] in read-only
 * mode, the one place that states the installation layout: this class only
 * binds that opening to a configured root, so a release is verified
 * identically whichever provider hands it to a scope. The provider installs
 * nothing and calls nothing remote: an installation is a fact a human or
 * another tool put on this machine beforehand.
 *
 * Handles are closed references, not ownership: closing one ends the scope
 * that held it and deletes nothing, because the installation is shared by
 * every scope that activates it.
 */
class LocalToolProvider(root: Path?) : ToolProvider {

    private val reader = ToolingInstaller.create(
        ToolingOptions(root = root, mode = ToolingMode.READ_ONLY),
    )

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
 * The configured catalogue, where one stands, selects the installing
 * opening; without one, the answer is the reading opening over the same
 * root. The choice reads configuration only: it never probes the network
 * or the installer.
 */
internal fun configuredToolProvider(): ToolProvider = ToolingInstaller.fromEnvironment()
