package dev.rubentxu.pipeline.v2.domain.tool

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.FailureKind
import kotlinx.serialization.Serializable

/**
 * A tool a pipeline declares it needs: a name, the version it asks for, and
 * optionally the digest the installed release must carry.
 *
 * A requirement is a declaration, not a location. It names no path and
 * fabricates none: where the tool is found is decided when the requirement
 * is acquired, by the provider that owns the local installations. The name
 * and the version are single path segments, because an acquisition maps
 * them onto an installation layout and a separator inside either would
 * address a place outside the tool that was named.
 */
@Serializable
data class ToolRequirement(
    val name: String,
    val version: String,
    val digest: Digest? = null,
) {
    init {
        require(name.isNotBlank() && isSingleSegment(name)) {
            "ToolRequirement.name must be one non-blank path segment, was '$name'"
        }
        require(version.isNotBlank() && isSingleSegment(version)) {
            "ToolRequirement.version must be one non-blank path segment, was '$version'"
        }
    }

    private fun isSingleSegment(value: String): Boolean =
        '/' !in value && '\\' !in value && value != "." && value != ".."
}

/**
 * One installed release of a tool: its name, its version and the digest that
 * identifies its content.
 *
 * The release is what an acquisition verified. It is the identity a scope
 * records durably: it says which release ran, and it carries no path, so a
 * record of it stays true on a machine where the tool lives somewhere else.
 */
@Serializable
data class ToolRelease(
    val name: String,
    val version: String,
    val digest: Digest,
) {
    init {
        require(name.isNotBlank()) { "ToolRelease.name must not be blank" }
        require(version.isNotBlank()) { "ToolRelease.version must not be blank" }
    }

    /** The requirement this release satisfies exactly. */
    fun satisfies(): ToolRequirement = ToolRequirement(name, version, digest)
}

/**
 * A release as it exists on this machine: where it is installed, which of
 * its directories go on `PATH`, and the variables it exports.
 *
 * The materialization is a runtime fact, acquired for the length of one
 * scope and then released. It is never recorded durably: a path that only
 * exists while a scope is open cannot be replayed, and a record that held
 * one would point at a place a later process may not find.
 */
@Serializable
data class ToolMaterialization(
    val release: ToolRelease,
    val root: String,
    val binDirectories: List<String>,
    val exports: Map<String, String>,
) {
    init {
        require(root.isNotBlank()) { "ToolMaterialization.root must not be blank" }
        require(binDirectories.none(String::isBlank)) {
            "ToolMaterialization.binDirectories must not carry a blank directory"
        }
        require(exports.keys.none(String::isBlank)) {
            "ToolMaterialization.exports must not carry a blank variable name"
        }
    }
}

/**
 * Why a tool requirement could not be turned into an activation.
 *
 * Each case names a different remedy: install the tool, ask for the version
 * that is installed, pin the digest the release actually carries, fix the
 * installation descriptor, or resolve the conflict between two tools. The
 * cases are never collapsed into one another, because a caller that cannot
 * tell them apart cannot act on the answer.
 */
sealed interface ToolRefusal {

    /** The sentence a caller may show, naming the case and its remedy. */
    val message: String

    /**
     * How the failure is classified.
     *
     * A state of the machine (absent, other version, other digest, unconfigured)
     * is infrastructure; a contradiction inside the declaration itself
     * (duplicates, conflicting exports, a reserved variable) is the author's;
     * a descriptor that does not conform is a schema failure.
     */
    val failureKind: FailureKind

    /** No release of the tool is installed under the requested version. */
    data class NotInstalled(val requirement: ToolRequirement) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' is not installed locally"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** A release is installed there, but it is a different version than the one requested. */
    data class VersionMismatch(
        val requirement: ToolRequirement,
        val installedVersion: String,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' is installed at version '$installedVersion' " +
                "but version '${requirement.version}' was requested"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installed release carries a different digest than the one the requirement pins. */
    data class DigestMismatch(
        val requirement: ToolRequirement,
        val expected: Digest,
        val actual: Digest,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' carries digest " +
                "'${actual.value}' but the requirement pins '${expected.value}'"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installation is there but its descriptor cannot be trusted as read. */
    data class InvalidDescriptor(
        val requirement: ToolRequirement,
        val detail: String,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' has an invalid " +
                "installation descriptor: $detail"
        override val failureKind: FailureKind = FailureKind.SCHEMA
    }

    /** No provider can answer because no local installation root is configured. */
    data object Unconfigured : ToolRefusal {
        override val message: String =
            "no local tool installation root is configured; install the tool or configure one"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /**
     * The provider that owns the requirement could not be asked, or did not answer.
     *
     * [reason] is the fixed word of the failure —the session is gone, the answer
     * never arrived, the broker of the run could not be reached— and nothing
     * else: a reason built from what the provider read could carry detail of
     * the backend that answered, which is not the run's to publish.
     */
    data class Unavailable(val reason: String) : ToolRefusal {
        init {
            require(reason.isNotBlank()) { "ToolRefusal.Unavailable.reason must not be blank" }
        }

        override val message: String = "the tool provider did not answer: $reason"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** One scope asked for two different releases of the same tool. */
    data class DuplicateTool(val name: String) : ToolRefusal {
        override val message: String =
            "tool '$name' is requested twice with different releases in one scope"
        override val failureKind: FailureKind = FailureKind.USER
    }

    /** Two tools of one scope export the same variable with different values. */
    data class ConflictingExports(
        val variable: String,
        val firstTool: String,
        val secondTool: String,
    ) : ToolRefusal {
        override val message: String =
            "tools '$firstTool' and '$secondTool' export '$variable' with different values"
        override val failureKind: FailureKind = FailureKind.USER
    }

    /** A tool exports `PATH`, which the activation composes structurally. */
    data class ReservedExport(val variable: String, val tool: String) : ToolRefusal {
        override val message: String =
            "tool '$tool' exports '$variable', which the tool activation composes; " +
                "declare the directories it needs instead"
        override val failureKind: FailureKind = FailureKind.USER
    }

    /** The catalogue that approves installations could not be read as written. */
    data class CatalogueInvalid(val detail: String) : ToolRefusal {
        override val message: String =
            "the tool catalogue could not be read: $detail"
        override val failureKind: FailureKind = FailureKind.SCHEMA
    }

    /** The recipe exists for the tool, but not for the platform this machine runs. */
    data class IncompatiblePlatform(
        val requirement: ToolRequirement,
        val required: String,
        val actual: String,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' is released for " +
                "platform '$required' but this machine is '$actual'"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The backend named by the recipe is not one the operator allows. */
    data class BackendNotAllowed(
        val requirement: ToolRequirement,
        val backend: String,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' would be installed " +
                "by backend '$backend', which is not allowed"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The source the recipe names is not an approved origin. */
    data class SourceNotApproved(
        val requirement: ToolRequirement,
        val source: String,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' would be obtained " +
                "from '$source', which is not an approved source"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installer binary the configuration names could not be used as configured. */
    data class InstallerUnavailable(val detail: String) : ToolRefusal {
        override val message: String =
            "the tool installer is unavailable: $detail"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installer ran and refused, or produced output that violated a stated limit. */
    data class InstallationFailed(
        val requirement: ToolRequirement,
        val detail: String,
    ) : ToolRefusal {
        override val message: String =
            "installing tool '${requirement.name}' version '${requirement.version}' failed: $detail"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installer did not finish inside the time the catalogue allows. */
    data class InstallationTimedOut(
        val requirement: ToolRequirement,
        val timeoutSeconds: Long,
    ) : ToolRefusal {
        override val message: String =
            "installing tool '${requirement.name}' version '${requirement.version}' exceeded " +
                "the allowed $timeoutSeconds seconds and was stopped"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installation was cancelled before it finished. */
    data class InstallationCancelled(val requirement: ToolRequirement) : ToolRefusal {
        override val message: String =
            "installing tool '${requirement.name}' version '${requirement.version}' was cancelled"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** Offline mode was asked for a release that is not present and locked. */
    data class OfflineUnavailable(val requirement: ToolRequirement) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' is not installed " +
                "and offline mode does not install it"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** Content produced by an installation does not carry the digest it was checked against. */
    data class ContentMismatch(
        val requirement: ToolRequirement,
        val expected: Digest,
        val actual: Digest,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' was produced with " +
                "digest '${actual.value}' but '${expected.value}' was required"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The installed tree cannot be moved to another machine or another root as it stands. */
    data class NotRelocatable(
        val requirement: ToolRequirement,
        val detail: String,
    ) : ToolRefusal {
        override val message: String =
            "tool '${requirement.name}' version '${requirement.version}' cannot be relocated: $detail"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }
}

/**
 * The outcome of composing acquired materializations over a parent `PATH`.
 *
 * Composition is the one place where the environment of a tool scope is
 * decided: the `PATH` is structural (the tools' directories first, then the
 * parent's, without duplicates) and the exports are lexical (the innermost
 * scope wins, because it is composed over the parent's environment). A
 * composition that cannot be decided is refused with its named reason.
 */
sealed interface ToolComposition {

    /** The environment overlay the scope launches its children with. */
    data class Composed(val environment: Map<String, String>) : ToolComposition

    /** The composition was refused; no child of the scope may run. */
    data class Refused(val reason: ToolRefusal) : ToolComposition
}
