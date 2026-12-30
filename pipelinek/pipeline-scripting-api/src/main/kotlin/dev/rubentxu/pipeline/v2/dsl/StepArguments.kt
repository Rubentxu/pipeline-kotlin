package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.scm.Scm
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement

/**
 * The owner of the construction of the workspace steps from the facts a
 * caller has already read.
 *
 * Each named factory is one valid case: it spells exactly the fields its
 * step occupies and builds the step the direct constructor builds, field
 * for field, defaults included. A field is carried as supplied, so a step
 * built here is the step that was there before the construction moved.
 *
 * Two invariants live here because they belong to the construction and to
 * nothing else: a `withTools` scope declares at least one requirement,
 * because a scope that activates nothing cannot fail. The remaining
 * refusals stay where they already were and keep their authority: a blank
 * file path is refused by the typed input the compiler projects the step
 * onto, and a checkout remote is refused by the builder that reads it, so
 * this object adds no second validation on top of the consumer's.
 */
internal object StepArguments {

    /** Builds the checkout of [scm]. */
    fun checkout(scm: Scm): StepSpec.Checkout = StepSpec.Checkout(scm)

    /** Builds the write of [text] to [file] in [encoding]. */
    fun writeFile(file: String, text: String, encoding: String = "UTF-8"): StepSpec.WriteFile =
        StepSpec.WriteFile(file = file, text = text, encoding = encoding)

    /** Builds the read of [file] in [encoding]. */
    fun readFile(file: String, encoding: String = "UTF-8"): StepSpec.ReadFile =
        StepSpec.ReadFile(file = file, encoding = encoding)

    /** Builds the existence check of [file]. */
    fun fileExists(file: String): StepSpec.FileExists = StepSpec.FileExists(file = file)

    /** Builds the scope that runs [steps] with [overrides] replaced. */
    fun withEnv(overrides: List<String>, steps: List<StepSpec>): StepSpec.WithEnv =
        StepSpec.WithEnv(overrides = overrides, steps = steps)

    /** Builds the scope that runs [steps] with [requirements] activated. */
    fun withTools(requirements: List<ToolRequirement>, steps: List<StepSpec>): StepSpec.WithTools {
        requireToolRequirements(requirements)
        return StepSpec.WithTools(requirements = requirements, steps = steps)
    }

    /**
     * The one construction rule a `withTools` scope carries.
     *
     * Throws [IllegalArgumentException] when [requirements] is empty: a
     * scope that activates nothing is a scope that cannot fail, and it
     * would read as a guarantee it never gave.
     */
    fun requireToolRequirements(requirements: List<ToolRequirement>) {
        require(requirements.isNotEmpty()) {
            "withTools declares at least one tool requirement"
        }
    }

    /** Builds the scope that runs [steps] with [reference] activated. */
    fun withEnvironment(reference: EnvironmentReference, steps: List<StepSpec>): StepSpec.WithEnvironment =
        StepSpec.WithEnvironment(reference = reference, steps = steps)

    /** Builds the scope that runs [steps] in [path]. */
    fun dir(path: String, steps: List<StepSpec>): StepSpec.Dir =
        StepSpec.Dir(path = path, steps = steps)

    /** Builds the archive selection the fields declare, absence included. */
    fun archiveArtifacts(
        artifacts: String,
        allowEmptyArchive: Boolean? = false,
        excludes: String = "",
        fingerprint: Boolean? = false,
        artifactName: String? = null,
    ): StepSpec.ArchiveArtifacts = StepSpec.ArchiveArtifacts(
        artifacts = artifacts,
        allowEmptyArchive = allowEmptyArchive,
        excludes = excludes,
        fingerprint = fingerprint,
        artifactName = artifactName,
    )

    /** Builds the query for the archive published under [artifactName]. */
    fun artifactQuery(artifactName: String, name: String = "artifactQuery"): StepSpec.ArtifactQuery =
        StepSpec.ArtifactQuery(artifactName = artifactName, name = name)

    /** Builds the deletion of the contents of [path]. */
    fun deleteDir(path: String = "."): StepSpec.DeleteDir = StepSpec.DeleteDir(path = path)

    /** Builds the removal of the files the selection matches. */
    fun cleanWs(deleteDirs: Boolean = true, patterns: List<String>? = null): StepSpec.CleanWs =
        StepSpec.CleanWs(deleteDirs = deleteDirs, patterns = patterns)
}
