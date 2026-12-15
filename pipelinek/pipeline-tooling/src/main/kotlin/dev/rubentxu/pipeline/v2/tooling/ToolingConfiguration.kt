package dev.rubentxu.pipeline.v2.tooling

import java.nio.file.Path

/**
 * The machine configuration of tool installation, read from system
 * properties first and environment variables second.
 *
 * Every setting has exactly one spelling in the property vocabulary and one
 * in the environment vocabulary, declared here and nowhere else: a second
 * declaration of the same name is a second authority, and the two drift the
 * first time only one of them is edited. An unset setting answers with its
 * absence (`null`, an empty command fallback or `false`), never with a
 * guessed path, because a guessed installation root would read tools from
 * a place nobody configured.
 *
 * The settings are facts about the machine, read at the moment a provider
 * is composed. Nothing here reads a file: the catalogue and lock files the
 * paths name are loaded by the provider that consumes them.
 */
object ToolingConfiguration {

    private const val ROOT_PROPERTY = "pipelinek.tools.root"
    private const val ROOT_ENVIRONMENT = "PIPELINEK_TOOLS_ROOT"
    private const val CATALOGUE_PROPERTY = "pipelinek.tools.catalogue"
    private const val CATALOGUE_ENVIRONMENT = "PIPELINEK_TOOLS_CATALOGUE"
    private const val LOCK_PROPERTY = "pipelinek.tools.lock"
    private const val LOCK_ENVIRONMENT = "PIPELINEK_TOOLS_LOCK"
    private const val INSTALLER_PROPERTY = "pipelinek.tools.installer"
    private const val INSTALLER_ENVIRONMENT = "PIPELINEK_TOOLS_INSTALLER"
    private const val INSTALLER_VERSION_PROPERTY = "pipelinek.tools.installer.version"
    private const val INSTALLER_VERSION_ENVIRONMENT = "PIPELINEK_TOOLS_INSTALLER_VERSION"
    private const val INSTALLER_LOCK_PROPERTY = "pipelinek.tools.installer.lock"
    private const val INSTALLER_LOCK_ENVIRONMENT = "PIPELINEK_TOOLS_INSTALLER_LOCK"
    private const val OFFLINE_PROPERTY = "pipelinek.tools.offline"
    private const val OFFLINE_ENVIRONMENT = "PIPELINEK_TOOLS_OFFLINE"

    /**
     * The root under which tool releases are installed, if one is configured.
     *
     * The same root the local provider reads, so a release installed by the
     * catalogue-driven provider is acquired by the local one and the other
     * way round: one layout, one root, two readers of the same fact.
     */
    fun installedRoot(): Path? = configuredPath(ROOT_PROPERTY, ROOT_ENVIRONMENT)

    /** The catalogue file an operator approved, if one is configured. */
    fun cataloguePath(): Path? = configuredPath(CATALOGUE_PROPERTY, CATALOGUE_ENVIRONMENT)

    /**
     * The lock file of verified installations, if one is configured.
     *
     * Absence means the provider derives the path from the catalogue or the
     * root; it never means the lock is invented under a guessed directory.
     */
    fun lockPath(): Path? = configuredPath(LOCK_PROPERTY, LOCK_ENVIRONMENT)

    /** The installer command to run, defaulting to `mise` on the `PATH`. */
    fun installerCommand(): List<String> {
        val configured = configuredValue(INSTALLER_PROPERTY, INSTALLER_ENVIRONMENT)
        return if (configured == null) listOf(DEFAULT_INSTALLER) else listOf(configured)
    }

    /**
     * The installer version the configuration pins, if it pins one.
     *
     * An installer whose reported version does not begin with this text is
     * refused before it installs anything: the tool that produces releases
     * is part of the receipt, and a silent upgrade of it changes what a
     * recipe means.
     */
    fun pinnedInstallerVersion(): String? = configuredValue(INSTALLER_VERSION_PROPERTY, INSTALLER_VERSION_ENVIRONMENT)

    /**
     * A pre-resolved installer lock file to seed an installation with, if configured.
     *
     * When present, the installation runs in locked mode and fails if the
     * lock does not resolve the recipe for this platform, instead of asking
     * a registry. The file is operator material; it is copied into the
     * isolated installation workspace and never read from the checkout the
     * pipeline runs in.
     */
    fun installerLockPath(): Path? = configuredPath(INSTALLER_LOCK_PROPERTY, INSTALLER_LOCK_ENVIRONMENT)

    /** Whether the machine configuration asks for offline acquisition. */
    fun offlineRequested(): Boolean {
        val value = configuredValue(OFFLINE_PROPERTY, OFFLINE_ENVIRONMENT) ?: return false
        return value.equals("true", ignoreCase = true) || value == "1" || value.equals("yes", ignoreCase = true)
    }

    private fun configuredPath(property: String, environment: String): Path? =
        configuredValue(property, environment)?.let(Path::of)

    private fun configuredValue(property: String, environment: String): String? =
        System.getProperty(property)?.takeIf(String::isNotBlank)
            ?: System.getenv(environment)?.takeIf(String::isNotBlank)

    /** The installer command assumed when no configuration names one. */
    const val DEFAULT_INSTALLER: String = "mise"
}
