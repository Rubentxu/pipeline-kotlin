package dev.rubentxu.pipeline.v2.domain.environment

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.FileBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.digest.Sha256
import dev.rubentxu.pipeline.v2.domain.tool.ToolMaterialization
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.domain.tool.composeToolEnvironment
import kotlinx.serialization.Serializable

/**
 * A reference to one reusable environment, by the identity that pins it.
 *
 * A reference names an environment and may pin the revision and the lock of
 * the definition it asks for. The name is a single path segment because a
 * catalogue maps names onto entries, and a separator inside a name would
 * address a place outside the catalogue. The revision and the lock stay
 * optional in the reference: an author may ask for the current revision of a
 * name, but the moment either pin is written, a provider that answers with a
 * different definition refuses the reference instead of substituting its own.
 *
 * The reference carries no variable value and no credential material: it is
 * an identity, and an identity is safe to record in a plan and to replay.
 */
@Serializable
data class EnvironmentReference(
    val name: String,
    val revision: String? = null,
    val lock: Digest? = null,
) {
    init {
        require(name.isNotBlank() && isSingleSegment(name)) {
            "EnvironmentReference.name must be one non-blank path segment, was '$name'"
        }
        require(revision == null || (revision.isNotBlank() && isSingleSegment(revision))) {
            "EnvironmentReference.revision must be one non-blank path segment, was '$revision'"
        }
    }

    private fun isSingleSegment(value: String): Boolean =
        '/' !in value && '\\' !in value && value != "." && value != ".."
}

/**
 * One reusable environment: the tools, the plain variables and the credential
 * references a `withEnvironment` scope activates around its body.
 *
 * The definition is a catalogue fact, not a plan fact: a plan carries only an
 * [EnvironmentReference], and the definition is resolved when the scope is
 * entered. That split is what keeps the three kinds apart. The [variables]
 * are plain configuration the author may read; the [credentials] are
 * references — a credential identifier and the variable it will occupy — and
 * their material is acquired at entry, never carried here. The [tools] are
 * requirements, and where a release is installed is answered by the tool
 * provider at entry. Nothing in this type can hold a secret value, because
 * no field has a place to put one.
 *
 * At least one of the three sources must contribute: a definition that
 * activates nothing would read as a guarantee it never gave.
 */
data class ReusableEnvironment(
    val name: String,
    val revision: String,
    val tools: List<ToolRequirement> = emptyList(),
    val variables: EnvironmentSpec = EnvironmentSpec.empty(),
    val credentials: List<CredentialBindingSpec> = emptyList(),
) {
    init {
        require(name.isNotBlank() && '/' !in name && '\\' !in name && name != "." && name != "..") {
            "ReusableEnvironment.name must be one non-blank path segment, was '$name'"
        }
        require(revision.isNotBlank() && '/' !in revision && '\\' !in revision && revision != "." && revision != "..") {
            "ReusableEnvironment.revision must be one non-blank path segment, was '$revision'"
        }
        require(tools.isNotEmpty() || variables.values.isNotEmpty() || credentials.isNotEmpty()) {
            "ReusableEnvironment '$name' declares nothing to activate"
        }
    }

    /** The reference that names this exact definition, lock included. */
    fun pinnedReference(): EnvironmentReference =
        EnvironmentReference(name = name, revision = revision, lock = lockDigest())

    /**
     * The fingerprint of this definition's content.
     *
     * The material is canonical: variables in name order, tools and
     * credentials in declaration order, and every field that decides what
     * the scope will do. A change to any of them changes the lock, so a
     * reference that pins the lock refuses a definition whose content moved
     * under the same revision.
     */
    fun lockDigest(): Digest {
        val material = buildString {
            append(name).append('\n')
            append(revision).append('\n')
            append(tools.joinToString(";") { tool ->
                "${tool.name}@${tool.version}#${tool.digest?.value.orEmpty()}"
            }).append('\n')
            append(
                variables.values.toSortedMap().entries.joinToString(";") { (key, value) -> "$key=$value" },
            ).append('\n')
            append(credentials.joinToString(";") { binding ->
                "${binding.kind}:${binding.credentialsId.value}:${binding.negotiatedVariable().orEmpty()}"
            })
        }
        return Digest("sha256:${Sha256.ofText(material)}")
    }
}

/**
 * The one credential shape this scope negotiates, as the variable it occupies.
 *
 * A text credential publishes its value in the variable; a file credential
 * publishes the path of its materialized file. Those are the two shapes whose
 * whole effect is one variable, so they compose with the plain variables and
 * the tool exports under one precedence rule. Any other binding kind is not
 * negotiated here and is refused by name instead of being projected through a
 * shape it does not have.
 */
fun CredentialBindingSpec.negotiatedVariable(): String? = when (this) {
    is StringBindingSpec -> variable
    is FileBindingSpec -> variable
    else -> null
}

/** Which source of one reusable environment published a variable. */
enum class EnvironmentVariableSource(val displayName: String) {
    TOOLS("tools"),
    VARIABLES("variables"),
    CREDENTIALS("credentials"),
}

/**
 * Why a reusable environment could not be resolved or composed.
 *
 * Each case names a different remedy: publish the environment, ask for the
 * revision or lock that exists, configure a catalogue, remove the credential
 * kind this scope does not negotiate, or resolve the two sources that publish
 * one variable. The cases are never collapsed into one another, because a
 * caller that cannot tell them apart cannot act on the answer.
 */
sealed interface EnvironmentRefusal {

    /** The sentence a caller may show, naming the case and its remedy. */
    val message: String

    /** How the failure is classified in the run's taxonomy. */
    val failureKind: FailureKind

    /** No definition is published under the name the reference asks for. */
    data class NotFound(val reference: EnvironmentReference) : EnvironmentRefusal {
        override val message: String =
            "no reusable environment named '${reference.name}' is published"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** A definition exists under that name, but at another revision than the pinned one. */
    data class RevisionMismatch(
        val reference: EnvironmentReference,
        val resolvedRevision: String,
    ) : EnvironmentRefusal {
        override val message: String =
            "reusable environment '${reference.name}' is published at revision " +
                "'$resolvedRevision' but revision '${reference.revision}' was pinned"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The pinned lock does not fingerprint the definition that was resolved. */
    data class LockMismatch(
        val reference: EnvironmentReference,
        val pinned: Digest,
        val computed: Digest,
    ) : EnvironmentRefusal {
        override val message: String =
            "reusable environment '${reference.name}' carries lock '${computed.value}' " +
                "but the reference pins '${pinned.value}'"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** No provider could answer because none is configured, or the one asked did not answer. */
    data class Unavailable(val reason: String) : EnvironmentRefusal {
        init {
            require(reason.isNotBlank()) { "EnvironmentRefusal.Unavailable.reason must not be blank" }
        }

        override val message: String = "the environment provider did not answer: $reason"
        override val failureKind: FailureKind = FailureKind.INFRASTRUCTURE
    }

    /** The definition binds a credential kind this scope does not negotiate. */
    data class UnsupportedCredentialType(
        val kind: String,
        val credentialsId: CredentialsId,
    ) : EnvironmentRefusal {
        override val message: String =
            "the reusable environment binds credential '$credentialsId' as a '$kind', " +
                "which an environment activation does not negotiate; bind text and file credentials only"
        override val failureKind: FailureKind = FailureKind.SCHEMA
    }

    /** Two sources of the one scope publish the same variable. */
    data class ConflictingVariable(
        val variable: String,
        val firstSource: EnvironmentVariableSource,
        val secondSource: EnvironmentVariableSource,
    ) : EnvironmentRefusal {
        override val message: String =
            "the reusable environment publishes '$variable' from both " +
                "${firstSource.displayName} and ${secondSource.displayName}; one scope cannot give it two values"
        override val failureKind: FailureKind = FailureKind.USER
    }

    /** A source publishes `PATH`, which only the tool composition may decide. */
    data class ReservedVariable(
        val variable: String,
        val source: EnvironmentVariableSource,
    ) : EnvironmentRefusal {
        override val message: String =
            "'$variable' is composed from the activated tools by the environment activation; " +
                "the ${source.displayName} cannot also publish it"
        override val failureKind: FailureKind = FailureKind.USER
    }

    /** The definition a provider answered with does not conform to its own identity. */
    data class InvalidDefinition(val detail: String) : EnvironmentRefusal {
        override val message: String =
            "the reusable environment definition is invalid: $detail"
        override val failureKind: FailureKind = FailureKind.SCHEMA
    }

    /** One of the tools could not be activated, for the reason named. */
    data class ToolRefused(val reason: ToolRefusal) : EnvironmentRefusal {
        override val message: String = reason.message
        override val failureKind: FailureKind get() = reason.failureKind
    }
}

/** The outcome of resolving one reference against one provider. */
sealed interface EnvironmentResolution {

    /** The definition the reference names, verified against every pin it carries. */
    data class Resolved(val definition: ReusableEnvironment) : EnvironmentResolution

    /** The reference could not be resolved, for the reason named. Nothing was acquired. */
    data class Refused(val reason: EnvironmentRefusal) : EnvironmentResolution
}

/**
 * The port that resolves a reference to the definition it names.
 *
 * Resolution is a lookup and nothing else: it acquires no tool, binds no
 * credential and reads no secret. A definition carries requirements and
 * references, so resolving it is safe before any scope opens — and it is
 * repeated at every entry, which is what makes a resumed run re-verify the
 * pins it was started with instead of trusting a copy the plan never held.
 *
 * There is exactly one source per provider and no substitution between them:
 * a provider whose source cannot be asked refuses ([EnvironmentRefusal.Unavailable])
 * instead of answering from somewhere else. Choosing which provider a run
 * gets is the composition's decision.
 */
fun interface EnvironmentProvider {

    /**
     * Resolves [reference] to its definition.
     *
     * On [EnvironmentResolution.Resolved] the definition satisfies every pin
     * the reference carries. On [EnvironmentResolution.Refused] nothing was
     * acquired and nothing needs closing.
     */
    fun resolve(reference: EnvironmentReference): EnvironmentResolution
}

/**
 * Why [definition] does not satisfy this reference, or null when it does.
 *
 * The check is the one every provider applies to whatever it resolved: the
 * definition must be the environment that was asked for, at the pinned
 * revision when one is pinned, under the pinned lock when one is pinned, and
 * every credential it binds must be a kind an activation negotiates. A
 * definition that fails is refused with the named reason and must not be
 * activated: a scope that ran a different environment than the one declared
 * would be running a pipeline nobody wrote.
 */
fun EnvironmentReference.checkAgainst(definition: ReusableEnvironment): EnvironmentRefusal? {
    if (definition.name != name) {
        return EnvironmentRefusal.InvalidDefinition(
            "the resolved definition names '${definition.name}' but '$name' was asked for",
        )
    }
    if (revision != null && revision != definition.revision) {
        return EnvironmentRefusal.RevisionMismatch(this, definition.revision)
    }
    val pinned = lock
    if (pinned != null) {
        val computed = definition.lockDigest()
        if (pinned != computed) return EnvironmentRefusal.LockMismatch(this, pinned, computed)
    }
    val unsupported = definition.credentials.firstOrNull { it.negotiatedVariable() == null }
    if (unsupported != null) {
        return EnvironmentRefusal.UnsupportedCredentialType(unsupported.kind, unsupported.credentialsId)
    }
    return null
}

/** The outcome of composing one resolved definition over its parent. */
sealed interface EnvironmentComposition {

    /** The plain overlay the scope launches its children with, credentials excluded. */
    data class Composed(val environment: Map<String, String>) : EnvironmentComposition

    /** The composition was refused; no child of the scope may run. */
    data class Refused(val reason: EnvironmentRefusal) : EnvironmentComposition
}

/**
 * Composes one reusable environment over its parent `PATH`, in the one order
 * every scope of this kind follows.
 *
 * The parent environment is the base the caller already carries. Over it:
 * the tools compose `PATH` structurally and contribute their exports (the
 * existing tool composition, unchanged); then the plain variables are laid
 * over the exports; then the credential variables are checked against
 * everything published so far. Within this one scope there is no lexical
 * order between its sources — they were declared together, not nested — so
 * two sources publishing one variable refuse the composition instead of one
 * silently winning. A variable published by an OUTER scope is a different
 * matter: this overlay is composed over the parent's environment, so the
 * declaration nearest the body wins, exactly as it does for `withEnv`.
 *
 * `PATH` is decided by the tool composition alone. When the definition
 * activates no tool, no `PATH` is synthesized: the parent's `PATH` reaches
 * the children as it was. Credential variables are only checked here, never
 * valued — their values arrive through the credential lease at entry.
 *
 * The function is pure: it reads no environment and mutates nothing, so
 * siblings composed over the same parent cannot observe one another.
 *
 * @param parentPath the `PATH` the parent scope launches with, or `null`
 *   when the parent carries none.
 * @param definition the resolved definition being activated.
 * @param materializations the tools this activation already acquired.
 */
fun composeReusableEnvironment(
    parentPath: String?,
    definition: ReusableEnvironment,
    materializations: List<ToolMaterialization>,
): EnvironmentComposition {
    val unsupported = definition.credentials.firstOrNull { it.negotiatedVariable() == null }
    if (unsupported != null) {
        return EnvironmentComposition.Refused(
            EnvironmentRefusal.UnsupportedCredentialType(unsupported.kind, unsupported.credentialsId),
        )
    }
    val credentialVariables = definition.credentials.map { binding ->
        binding.credentialsId to requireNotNull(binding.negotiatedVariable())
    }
    val seenCredentials = mutableSetOf<String>()
    for ((_, variable) in credentialVariables) {
        if (variable == "PATH") {
            return EnvironmentComposition.Refused(
                EnvironmentRefusal.ReservedVariable(variable, EnvironmentVariableSource.CREDENTIALS),
            )
        }
        if (!seenCredentials.add(variable)) {
            return EnvironmentComposition.Refused(
                EnvironmentRefusal.ConflictingVariable(
                    variable,
                    EnvironmentVariableSource.CREDENTIALS,
                    EnvironmentVariableSource.CREDENTIALS,
                ),
            )
        }
    }
    if ("PATH" in definition.variables.values) {
        return EnvironmentComposition.Refused(
            EnvironmentRefusal.ReservedVariable("PATH", EnvironmentVariableSource.VARIABLES),
        )
    }

    val published = LinkedHashMap<String, EnvironmentVariableSource>()
    val environment = LinkedHashMap<String, String>()
    if (materializations.isNotEmpty()) {
        val composed = when (
            val composition = composeToolEnvironment(parentPath, materializations)
        ) {
            is dev.rubentxu.pipeline.v2.domain.tool.ToolComposition.Composed -> composition
            is dev.rubentxu.pipeline.v2.domain.tool.ToolComposition.Refused ->
                return EnvironmentComposition.Refused(
                    EnvironmentRefusal.ToolRefused(composition.reason),
                )
        }
        for ((variable, value) in composed.environment) {
            environment[variable] = value
            published[variable] = EnvironmentVariableSource.TOOLS
        }
    }
    for ((variable, value) in definition.variables.values) {
        val existing = published[variable]
        if (existing != null) {
            return EnvironmentComposition.Refused(
                EnvironmentRefusal.ConflictingVariable(
                    variable,
                    existing,
                    EnvironmentVariableSource.VARIABLES,
                ),
            )
        }
        environment[variable] = value
        published[variable] = EnvironmentVariableSource.VARIABLES
    }
    for ((_, variable) in credentialVariables) {
        val existing = published[variable]
        if (existing != null) {
            return EnvironmentComposition.Refused(
                EnvironmentRefusal.ConflictingVariable(
                    variable,
                    existing,
                    EnvironmentVariableSource.CREDENTIALS,
                ),
            )
        }
        published[variable] = EnvironmentVariableSource.CREDENTIALS
    }
    return EnvironmentComposition.Composed(environment)
}
