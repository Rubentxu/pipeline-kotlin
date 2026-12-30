package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.credentials.api.SecretStore
import dev.rubentxu.pipeline.v2.credentials.api.SecretStoreException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.MismatchedSecretException
import dev.rubentxu.pipeline.v2.domain.credentials.LinkedSecretRef
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.SshPrivateKey
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePassword

/**
 * The credential a checkout declared, resolved against the store that holds it.
 *
 * **The request is not the capability.** A [CredentialsId] is only a name: it
 * asks, and says nothing about what may be used. [resolve] turns that name
 * into a [ScopedCredential] — what the store actually granted, in the kind the
 * credential itself declares — and only that granted value reaches a
 * transport. The kind is the transport: a secret text is a token for a remote
 * over HTTPS, a user name and a password are a Basic header, and a private
 * key is an SSH identity. The kind is never inferred from the bytes.
 *
 * **Identity and scope are confirmed before any effect.** This class is the
 * only reader of the store on the checkout path, and the executor resolves
 * through it before the applier writes a single credential file and before
 * git is spawned. A store that denies the id therefore leaves nothing
 * behind: no process ran and no temporary file was written.
 *
 * **Secrets are retained only during their use.** The bytes handed out are
 * copies, so a checkout that wipes its own cannot wipe the store's, and this
 * class keeps no copy of its own once [resolve] returns: the copy lives in
 * the [ScopedCredential], reaches the applier, and the executor's close is
 * what wipes the files the applier wrote from it.
 *
 * The resolution happens here and not in the applier, because a credential
 * that is more than one secret cannot be projected into a single secret
 * handle by any store: a user name and a password live in ONE credential,
 * and a handle carries ONE secret. A seam that took a handle would be a seam
 * no store can honour, and the checkout would fail before it wrote a byte.
 *
 * A declared credential that cannot be resolved is a misconfiguration and
 * surfaces before any subprocess: silently dropping it would let a run
 * believe it authenticated a private remote when the checkout fell back to
 * anonymous.
 *
 * @param configuredStore the store wired into the executor at composition
 *   time. It wins over the store a request carries, because the composition
 *   is the authority that decided where credentials live; the request's
 *   store is the fallback for compositions that wire none.
 */
internal class CheckoutCredentials(
    private val configuredStore: SecretStore?,
) {

    /**
     * The credential [credentialsId] names, resolved into what its transport needs.
     *
     * @param credentialsId the declared reference, or null when the checkout
     *   declared no credential and runs unauthenticated by design.
     * @param requestStore the store the request carries, used only when no
     *   store was configured.
     * @return the granted credential, or null when none was declared.
     * @throws IllegalStateException when a credential was declared but no
     *   store can resolve it: the intent must not be silently dropped.
     * @throws IllegalArgumentException when the store does not hold the
     *   declared credential, or the passphrase it names.
     * @throws MismatchedSecretException when the store holds a kind of
     *   credential a checkout cannot use, or a passphrase link that names
     *   anything other than a single secret.
     */
    fun resolve(credentialsId: CredentialsId?, requestStore: SecretStore?): ScopedCredential? {
        // The effective store is computed ONCE, so the fail-closed branch and
        // the resolution branch share the same view of the seam.
        val effectiveStore: SecretStore? = configuredStore ?: requestStore
        if (credentialsId == null) return null
        val store = effectiveStore ?: error(
            "scm-git.checkout: credentialsRef declared as '${credentialsId.value}' but no " +
                "SecretStore was provided to resolve it. Either supply a SecretStore " +
                "(LocalSecretStore via PIPELINE_CREDENTIALS_STORE, or wire one into " +
                "GitCheckoutExecutor / GitCheckoutRequest) or remove credentialsRef from the " +
                "pipeline script. The credentials intent MUST NOT be silently dropped.",
        )
        val credential = try {
            store.get(credentialsId)
        } catch (e: SecretStoreException) {
            throw IllegalArgumentException("Could not find credentials entry with ID '${credentialsId.value}'", e)
        }
        return when (credential) {
            // String channel: API token via the credential helper.
            is SecretText ->
                ScopedCredential.Token(credential.bytes.copyOf())
            // UsernamePassword channel: Basic auth over the per-host configuration.
            is UsernamePassword ->
                ScopedCredential.Basic(credential.username, credential.password.copyOf())
            // SSH channel: the private key, and the passphrase it names.
            is SshPrivateKey ->
                ScopedCredential.Ssh(
                    credential.privateKey.copyOf(),
                    resolvePassphrase(store, credential.passphraseRef),
                )
            else -> {
                // Unsupported credential kind for git checkout.
                // MismatchedSecretException verbatim wording.
                throw MismatchedSecretException(
                    credentialId = credentialsId,
                    expectedKind = "SecretText|UsernamePassword|SshPrivateKey",
                    actualKind = credential::class.simpleName ?: "Unknown"
                )
            }
        }
    }

    /**
     * The passphrase a private key names, or null when the key has none.
     *
     * The passphrase is a LINK to another credential, and that credential is a
     * single secret: a link that named anything else is a credential whose
     * shape contradicts the link, and it is refused rather than read as
     * whatever it happens to be.
     */
    private fun resolvePassphrase(
        store: SecretStore,
        passphraseRef: LinkedSecretRef?,
    ): ByteArray? {
        if (passphraseRef == null) return null
        val referenced = try {
            store.get(passphraseRef.credentialsId)
        } catch (e: SecretStoreException) {
            throw IllegalArgumentException(
                "Could not find the passphrase credential '${passphraseRef.credentialsId.value}'",
                e,
            )
        }
        if (referenced !is SecretText) {
            throw MismatchedSecretException(
                credentialId = passphraseRef.credentialsId,
                expectedKind = "SecretText",
                actualKind = referenced::class.simpleName ?: "Unknown",
            )
        }
        return referenced.bytes.copyOf()
    }
}

/**
 * The credential a checkout declared, resolved into what its transport needs.
 *
 * The three cases are the three transports, and the kind of the credential in
 * the store is what says which one applies. The bytes are COPIES: the store
 * keeps its own, and a checkout that wiped its copy must not have wiped the
 * store's.
 */
internal sealed interface ScopedCredential {
    /** A token for a remote over HTTPS. */
    data class Token(val bytes: ByteArray) : ScopedCredential

    /** A user name and a password for a remote over HTTPS. */
    data class Basic(val username: String, val password: ByteArray) : ScopedCredential

    /** A private key, and the passphrase of that key when it has one. */
    data class Ssh(val privateKey: ByteArray, val passphrase: ByteArray?) : ScopedCredential
}
