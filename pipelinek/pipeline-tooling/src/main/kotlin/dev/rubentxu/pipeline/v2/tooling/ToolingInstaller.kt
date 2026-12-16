package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolProvider
import java.nio.file.Path

/**
 * How far the shape of this contract may still change.
 *
 * [EXPERIMENTAL] is delivered and usable, and its shape may still change:
 * a change that breaks it ships only as a new contract version, so a
 * consumer sealed against the old version is diagnosed instead of broken
 * silently. [PUBLISHED] would mean the shape is frozen and a break is a
 * defect. The distinction is declared here, in the descriptor every sealed
 * package carries, so no consumer has to guess which promise it holds.
 */
enum class ToolingMaturity {

    /** The contract is delivered, and its shape may change only behind a new contract version. */
    EXPERIMENTAL,

    /** The contract shape is frozen; changing it breaks the promise consumers compiled against. */
    PUBLISHED,
}

/**
 * The identity a sealed tooling package declares about the contract it speaks.
 *
 * [contractVersion] is the version of the facade contract itself, not of
 * the product build: two packages built by different product versions that
 * declare the same contract version are interchangeable for a consumer,
 * and a package that declares a different one is refused by name before
 * anything of it runs. [maturity] states how far that contract's shape may
 * still change.
 */
data class ToolingDescriptor(
    val contractVersion: Int,
    val maturity: ToolingMaturity,
) {
    init {
        require(contractVersion > 0) { "ToolingDescriptor.contractVersion must be positive, was $contractVersion" }
    }
}

/**
 * Whether an opening reads what stands installed, installs what is
 * missing, or stays offline and never installs.
 *
 * The mode is stated at construction because the three answers differ in
 * what they may do, not only in what they return: a reading opening never
 * runs an installer and never writes a lock, an installing opening may do
 * both under a catalogue, and an offline opening verifies and consumes
 * what stands installed but obtains nothing. A caller chooses the mode
 * its situation allows; no opening upgrades itself into another mode.
 */
enum class ToolingMode {

    /** Answers only from releases already installed and verified; installs nothing, writes no lock. */
    READ_ONLY,

    /** Installs a missing release from an approved catalogue, verifying it before publication. */
    INSTALL,

    /** Like [INSTALL] without the obtaining: present content is consumed, absent content is refused. */
    OFFLINE,
}

/**
 * The named facts one tool opening is built from: where releases stand,
 * which mode it runs in, and the approval and bounds an installation may
 * use.
 *
 * Every field is named at the call site, so a reader sees which fact is
 * which without counting positions. The fields a mode does not use must
 * stay absent: a reading opening that also carries a catalogue is a
 * contradiction the construction refuses, because silently ignoring the
 * catalogue would let code believe it installed while it only read. An
 * installing or offline opening needs a catalogue or the named error of
 * the catalogue that could not be read, because without either it would
 * approve installations by absence.
 *
 * The defaults are the machine defaults: the installer on the `PATH`, the
 * catalogue limits, the current platform and the thread's interruption as
 * the cancellation check. A caller that states none of them still states
 * a complete opening.
 */
data class ToolingOptions(
    val root: Path?,
    val mode: ToolingMode,
    val catalogue: ToolCatalogue? = null,
    val limits: ToolInstallLimits = ToolInstallLimits(),
    val lockFile: Path? = null,
    val installerCommand: List<String> = listOf(ToolingConfiguration.DEFAULT_INSTALLER),
    val pinnedInstallerVersion: String? = null,
    val seededInstallerLock: Path? = null,
    val platform: ToolPlatform = ToolPlatform.current(),
    val catalogueError: String? = null,
    val cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
) {
    init {
        require(installerCommand.isNotEmpty() && installerCommand.none(String::isBlank)) {
            "ToolingOptions.installerCommand must name a binary"
        }
        when (mode) {
            ToolingMode.READ_ONLY -> require(
                catalogue == null && catalogueError == null && seededInstallerLock == null,
            ) {
                "ToolingOptions in read-only mode carries no catalogue; use install or offline mode to install"
            }
            ToolingMode.INSTALL, ToolingMode.OFFLINE -> require(catalogue != null || catalogueError != null) {
                "ToolingOptions in install or offline mode needs a catalogue or the named catalogue error"
            }
        }
    }
}

/**
 * What a sealed tooling package answered when only its declared identity
 * was read, before anything of it was built or run.
 *
 * The check exists so a consumer that loads its tooling from a sealed
 * package can refuse an incompatible package by name: the diagnosis
 * carries the versions both sides speak, and no provider of the package
 * was constructed — let alone asked to install — to produce it.
 */
sealed interface ToolingSealedCheck {

    /** The package declares the contract version this consumer speaks, with its descriptor. */
    data class Compatible(val descriptor: ToolingDescriptor) : ToolingSealedCheck

    /** The package declares a different contract version; nothing of it was built. */
    data class Incompatible(
        val expectedVersion: Int,
        val foundVersion: Int,
    ) : ToolingSealedCheck {
        /** The sentence a caller may show, naming both versions and the remedy. */
        val message: String =
            "the sealed tooling package declares contract version $foundVersion but this consumer " +
                "speaks version $expectedVersion; replace the package with one built for version $expectedVersion"
    }

    /** No facade identity could be read from the package at all. */
    data class Unreadable(val detail: String) : ToolingSealedCheck {
        /** The sentence a caller may show, naming what was looked for. */
        val message: String =
            "the sealed tooling package carries no readable contract identity: $detail"
    }
}

/**
 * The one entry that turns typed options into a verified tool opening.
 *
 * A consumer states a [ToolingOptions] — root, mode, and the approval an
 * installation may act on — and receives the domain [ToolProvider] for
 * it: requirements go in, and verified materializations or the named
 * refusals of the domain contract come out. How a missing release is
 * obtained, staged, verified and published is the implementation's own
 * contract and never reaches the caller.
 *
 * The entry is versioned. [descriptor] declares the contract version and
 * maturity every package built from this source carries, and
 * [sealedCheck] reads that identity out of a sealed package by loading
 * only this facade class — an incompatible package is thereby diagnosed
 * before any provider is constructed or installer probed.
 *
 * This module depends on the domain contract only. Nothing here names a
 * hosting product, and a consumer in any process reaches the same opening
 * through the same options.
 */
object ToolingInstaller {

    /** The contract version every package built from this source declares. */
    const val CONTRACT_VERSION: Int = 1

    private const val FACADE_CLASS: String = "dev.rubentxu.pipeline.v2.tooling.ToolingInstaller"

    /** The identity this package declares: its contract version and maturity. */
    val descriptor: ToolingDescriptor = ToolingDescriptor(
        contractVersion = CONTRACT_VERSION,
        maturity = ToolingMaturity.EXPERIMENTAL,
    )

    /**
     * Opens the provider [options] describe, in the mode they state.
     *
     * Reading opens the installed tree only. Installing and offline open
     * the catalogue-driven provider, the offline one with obtaining
     * disabled. The answer is a domain provider either way, so a caller
     * holding it cannot tell — and does not need to tell — which
     * implementation stands behind it.
     *
     * @throws IllegalArgumentException when the options contradict their
     *   mode; the message names the field and the mode that owns it.
     */
    fun create(options: ToolingOptions): ToolProvider = when (options.mode) {
        ToolingMode.READ_ONLY -> InstalledToolReader(options.root)
        ToolingMode.INSTALL -> installerOf(options, offline = false)
        ToolingMode.OFFLINE -> installerOf(options, offline = true)
    }

    /**
     * The opening the machine configuration in [ToolingConfiguration] names.
     *
     * With no catalogue configured, the answer is the reading opening over
     * the configured root: presence in the installed tree, verified, is
     * the whole answer. With one, the catalogue file is read whole — a
     * catalogue that cannot be read is carried as the named error every
     * acquisition then refuses with, never invented in its place — and
     * the offline fact of the configuration selects the offline mode.
     */
    fun fromEnvironment(): ToolProvider {
        val cataloguePath = ToolingConfiguration.cataloguePath()
            ?: return create(
                ToolingOptions(root = ToolingConfiguration.installedRoot(), mode = ToolingMode.READ_ONLY),
            )
        var catalogue: ToolCatalogue? = null
        var limits = ToolInstallLimits()
        var error: String? = null
        when (val loaded = ToolCatalogueFile.loadCatalogue(cataloguePath)) {
            is CatalogueLoad.Loaded -> {
                catalogue = loaded.catalogue
                limits = loaded.limits
            }
            is CatalogueLoad.Failed -> error = loaded.detail
        }
        val lockPath = ToolingConfiguration.lockPath()
            ?: cataloguePath.toAbsolutePath().parent?.resolve("tool-lock.json")
            ?: ToolingConfiguration.installedRoot()?.resolve("tool-lock.json")
        val mode = if (ToolingConfiguration.offlineRequested()) ToolingMode.OFFLINE else ToolingMode.INSTALL
        return create(
            ToolingOptions(
                root = ToolingConfiguration.installedRoot(),
                mode = mode,
                catalogue = catalogue,
                limits = limits,
                lockFile = lockPath,
                installerCommand = ToolingConfiguration.installerCommand(),
                pinnedInstallerVersion = ToolingConfiguration.pinnedInstallerVersion(),
                seededInstallerLock = ToolingConfiguration.installerLockPath(),
                catalogueError = error,
            ),
        )
    }

    /**
     * Reads the identity the package on [loader] declares, building nothing of it.
     *
     * Only the facade class is loaded, and only its declared contract
     * version is read first: a package built for another version is
     * answered [ToolingSealedCheck.Incompatible] at that point, without
     * its provider class being loaded, constructed or probed. A package
     * that declares this version has its descriptor read field by field
     * and answered as a [ToolingSealedCheck.Compatible] descriptor of this
     * consumer's own types.
     */
    fun sealedCheck(loader: ClassLoader): ToolingSealedCheck {
        val facade = try {
            Class.forName(FACADE_CLASS, true, loader)
        } catch (error: Exception) {
            return ToolingSealedCheck.Unreadable("no tooling facade stands on the given loader: ${error.message}")
        }
        val foundVersion = try {
            facade.getField("CONTRACT_VERSION").getInt(null)
        } catch (error: Exception) {
            return ToolingSealedCheck.Unreadable("the tooling facade declares no contract version: ${error.message}")
        }
        if (foundVersion != CONTRACT_VERSION) {
            return ToolingSealedCheck.Incompatible(
                expectedVersion = CONTRACT_VERSION,
                foundVersion = foundVersion,
            )
        }
        return readDescriptorOf(facade)
    }

    private fun readDescriptorOf(facade: Class<*>): ToolingSealedCheck {
        val sealedDescriptor = try {
            val instance = facade.getField("INSTANCE").get(null)
                ?: return ToolingSealedCheck.Unreadable("the tooling facade carries no instance to read")
            instance.javaClass.getMethod("getDescriptor").invoke(instance)
                ?: return ToolingSealedCheck.Unreadable("the tooling facade carries no descriptor to read")
        } catch (error: Exception) {
            return ToolingSealedCheck.Unreadable("the tooling descriptor could not be read: ${error.message}")
        }
        val version = try {
            sealedDescriptor.javaClass.getMethod("getContractVersion").invoke(sealedDescriptor) as Int
        } catch (error: Exception) {
            return ToolingSealedCheck.Unreadable("the tooling descriptor carries no contract version: ${error.message}")
        }
        if (version != CONTRACT_VERSION) {
            return ToolingSealedCheck.Incompatible(
                expectedVersion = CONTRACT_VERSION,
                foundVersion = version,
            )
        }
        val maturityName = try {
            sealedDescriptor.javaClass.getMethod("getMaturity").invoke(sealedDescriptor)?.toString()
        } catch (error: Exception) {
            return ToolingSealedCheck.Unreadable("the tooling descriptor carries no maturity: ${error.message}")
        }
        val maturity = ToolingMaturity.entries.firstOrNull { it.name == maturityName }
            ?: return ToolingSealedCheck.Unreadable("the tooling descriptor declares an unknown maturity '$maturityName'")
        return ToolingSealedCheck.Compatible(ToolingDescriptor(contractVersion = version, maturity = maturity))
    }

    private fun installerOf(options: ToolingOptions, offline: Boolean): ToolProvider = MiseToolProvider(
        root = options.root,
        catalogue = options.catalogue,
        limits = options.limits,
        lockFile = options.lockFile,
        installerCommand = options.installerCommand,
        pinnedInstallerVersion = options.pinnedInstallerVersion,
        offline = offline,
        platform = options.platform,
        seededMiseLock = options.seededInstallerLock,
        catalogueError = options.catalogueError,
        cancelled = options.cancelled,
    )
}
