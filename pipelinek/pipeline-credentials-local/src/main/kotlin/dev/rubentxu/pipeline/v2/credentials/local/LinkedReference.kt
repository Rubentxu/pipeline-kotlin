package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.domain.CredentialsId

/**
 * The decision over one hop of a linked-secret reference.
 *
 * A linked part names another credential, and that credential may name
 * another one in turn. This decision says what one hop is: the secret text
 * at the end of the chain, a credential whose own linked part the walk must
 * follow, or a refusal. It is built only from facts already read — the
 * reference, the kind of credential it names (or that there is none) and
 * the references already walked — so it never opens a seal and never copies
 * secret material. The caller performs the effect the decision names: it
 * opens the entry, reads its value or follows the next reference, and it
 * raises the refusal with the wording its own contract publishes. A
 * decision therefore carries identifiers and kind names only, and no
 * message built from one can include a secret value.
 */
internal sealed interface LinkedReferenceDecision {

    /** The referenced credential is secret text: its value is the answer. */
    data object TerminalValue : LinkedReferenceDecision

    /** The referenced credential is a private key: follow its passphrase reference. */
    data object FollowSshPassphrase : LinkedReferenceDecision

    /** The referenced credential is a certificate: follow its password reference. */
    data object FollowCertificatePassword : LinkedReferenceDecision

    /** The store holds no credential under the referenced id. */
    data class NotFound(val refId: CredentialsId) : LinkedReferenceDecision

    /** The referenced credential is a kind a linked reference cannot resolve to. */
    data class Mismatch(
        val refId: CredentialsId,
        val actualKindName: String,
    ) : LinkedReferenceDecision

    /** The reference was already walked: the chain closes on itself. */
    data class Circular(
        val chain: List<CredentialsId>,
        val refId: CredentialsId,
    ) : LinkedReferenceDecision

    /** The walk reached the depth cap without reaching secret text. */
    data object TooDeep : LinkedReferenceDecision
}

/**
 * Whether a linked-ref part carries a reference at all.
 *
 * The part reader already raises for the absent marker, so this is the
 * null-safety net that lets the caller pass a part straight to resolution:
 * a present reference, or the wording of the refusal when there is none.
 */
internal sealed interface LinkedReferencePresence {

    /** The part carries this reference. */
    data class Present(val refId: CredentialsId) : LinkedReferencePresence

    /** The part carries no reference; [message] is the refusal's wording. */
    data class Absent(val message: String) : LinkedReferencePresence
}

/**
 * Decides the hops of a linked-secret chain from facts already read.
 *
 * One owner for the hop policy — circular first, then the depth cap, then
 * absence, then the kind — so the walk in the store asks here what a hop
 * is instead of re-deciding it per credential kind. Deciding mutates
 * nothing: [visited] is read and never written, and the caller records a
 * reference as walked once the hop proceeds.
 */
internal object LinkedReference {

    /** The longest chain a resolution walks before refusing it. */
    const val MAX_DEPTH = 16

    /** The one part a secret text credential carries. */
    const val SECRET_TEXT_VALUE_PART = "value"

    /**
     * Decides one hop from the reference, the kind it names and the
     * references already walked.
     *
     * @param refId the credential the linked part names
     * @param kindId the kind of that credential, or null when the store
     *   holds no credential under [refId]
     * @param visited the references already walked, in walk order
     * @return the decision for this hop; a decision that proceeds is taken
     *   only for a credential that exists, so the caller may open it
     */
    fun decide(
        refId: CredentialsId,
        kindId: Short?,
        visited: Set<CredentialsId>,
    ): LinkedReferenceDecision {
        if (refId in visited) {
            return LinkedReferenceDecision.Circular(visited.toList(), refId)
        }
        if (visited.size >= MAX_DEPTH) {
            return LinkedReferenceDecision.TooDeep
        }
        if (kindId == null) {
            return LinkedReferenceDecision.NotFound(refId)
        }
        return when (kindId) {
            CredentialKinds.SECRET_TEXT -> LinkedReferenceDecision.TerminalValue
            CredentialKinds.SSH_PRIVATE_KEY -> LinkedReferenceDecision.FollowSshPassphrase
            CredentialKinds.CERTIFICATE -> LinkedReferenceDecision.FollowCertificatePassword
            else -> LinkedReferenceDecision.Mismatch(
                refId,
                CredentialKinds.nameOf(kindId) ?: "an unknown kind of credential",
            )
        }
    }

    /**
     * Whether a linked-ref part carries its reference.
     *
     * @param refId the reference the part was read as carrying, if any
     * @param absentMessage the refusal's wording when the part carries none
     * @return [LinkedReferencePresence.Present] with the reference, or
     *   [LinkedReferencePresence.Absent] with [absentMessage]
     */
    fun presence(refId: CredentialsId?, absentMessage: String): LinkedReferencePresence =
        if (refId == null) {
            LinkedReferencePresence.Absent(absentMessage)
        } else {
            LinkedReferencePresence.Present(refId)
        }

    /** Whether [partName] is the part a secret text credential carries. */
    fun isSecretTextValuePart(partName: String): Boolean =
        partName == SECRET_TEXT_VALUE_PART
}
