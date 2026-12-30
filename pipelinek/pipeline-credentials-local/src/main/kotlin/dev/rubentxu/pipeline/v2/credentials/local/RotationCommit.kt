package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.api.CredentialsStoreCommitException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText

/**
 * The rotation of a credential store: from the store as it stands and
 * the rotation asked of it, to the store committed or the failure
 * reported.
 *
 * The owner keeps what this class must not own: the passphrase and its
 * session, the keys and every buffer that holds them, and how long
 * each one lives. What the owner hands over is narrow and already
 * open — the adapter that reads, locks and replaces the file, the
 * session's open check and passphrase proof, the derivation and
 * buffering of keys, and the entries a rotation starts from — and
 * this class performs the tramo the contract names: reading the
 * entries under the lock, sealing the rotated credential in place of
 * the one it replaces, and publishing the result through the adapter,
 * which is the one place the store file is replaced. Until that
 * publication happens the store file still holds the version that
 * was there, readable as it was; a publication that fails is
 * reported and leaves that version standing, and the temporary the
 * publication wrote is removed by the adapter that wrote it. No
 * refusal raised here carries a secret value, and no key derived for
 * a rotation outlives the rotation.
 *
 * Removing an entry and rotating one are the same tramo with a
 * different decision: both start from the entries the store holds,
 * and both end by publishing what will be held instead. Rotating
 * re-seals the entry under the header the store will carry, so a
 * legacy store is migrated by the same write; removing rewrites the
 * entries in the framing the store already has. A bound reference, a
 * resolved secret and a sealed envelope stay three different things:
 * this tramo moves sealed entries and never resolves a reference,
 * and it never hands key material to anyone but the seal.
 *
 * @param persistence the adapter that reads, locks and replaces the file
 * @param requireOpen refuses when the owner's session has been closed
 * @param validatePassphrase proves the passphrase against the store
 *   bytes; removing is authorized by that proof alone
 * @param deriveKek derives the wrapping key under a header, as a buffer
 *   the session owns
 * @param secret takes ownership of a key buffer for the session
 * @param parsedEntries the entries a rotation starts from, parsed under
 *   the header they live under
 */
internal class RotationCommit(
    private val persistence: StorePersistence,
    private val requireOpen: () -> Unit,
    private val validatePassphrase: (ByteArray) -> Unit,
    private val deriveKek: (LocalSecretStore.StoreHeader) -> SecretBuffer,
    private val secret: (ByteArray) -> SecretBuffer,
    private val parsedEntries: (LocalSecretStore.StoreHeader, ByteArray?) -> Map<String, StoreEntry>,
) {

    /**
     * Removes a credential.
     *
     * The store keeps the format it has: the entries are read and
     * written back in the framing of the version its header declares.
     * Removing a credential that is not there writes nothing.
     *
     * @param id the credential identifier to remove
     * @throws LocalSecretStore.SecretStorePassphraseMismatchException if
     *   the passphrase does not match the store: the key is the
     *   authorization to change what is inside, so it is checked
     *   before anything is written and a mismatch leaves the store
     *   exactly as it was
     * @throws CredentialsStoreCommitException when the store could not
     *   be replaced. The store keeps the content it had.
     */
    fun remove(id: CredentialsId) {
        requireOpen()
        persistence.withExclusiveLock {
            if (!persistence.hasContent()) return
            val fileBytes = persistence.read()
            validatePassphrase(fileBytes)
            val hdr = SecretEnvelope.decode(fileBytes).headerOrRefuse()

            // The store keeps the format it has: the entries are read and
            // written back in the framing of the version its header declares.
            val format = StoreCodec.of(hdr.version)
            val entries: MutableMap<String, StoreEntry> = format.read(fileBytes).toMutableMap()
            entries.remove(id.value) ?: return // Not found, no-op

            // Rewrite without the removed entry
            persistence.commit(StoreTransition.encode(hdr, entries.values))
        }
    }

    /**
     * Re-encrypts a credential with new content, preserving the data key.
     *
     * The existing credential is replaced by the new one under the
     * same identifier; every other entry keeps sealing under the
     * header the store will carry, so the ability to read them is
     * preserved while this one changes. A legacy store is migrated
     * by this write, and the migrated bytes are opened before they
     * are published.
     *
     * @param id the credential identifier (must already exist)
     * @param credential the new typed credential to store
     * @throws LocalSecretStore.SecretStoreTamperException if the
     *   credential doesn't exist, or when an entry of the legacy
     *   store does not open. The store is not migrated and keeps the
     *   content it had.
     * @throws CredentialsStoreCommitException when the store could not
     *   be replaced, or when the migrated store would not open. The
     *   store keeps the content it had.
     */
    fun rotate(id: CredentialsId, credential: Credential) {
        requireOpen()
        persistence.withExclusiveLock {
            if (!persistence.exists()) {
                throw LocalSecretStore.SecretStoreTamperException("Store file does not exist")
            }
            if (!persistence.hasContent()) {
                throw LocalSecretStore.SecretStoreTamperException("Credential not found: ${id.value}")
            }

            val fileBytes = persistence.read()
            val source = SecretEnvelope.decode(fileBytes).headerOrRefuse()
            val kek = deriveKek(source)
            try {
                // Get DEK from header (reuse existing DEK)
                val dek = secret(CredentialCrypto.unwrapDek(kek.bytes(), source.wrappedDek))
                try {
                    // The header the store will carry and the entries it will hold
                    // under it. The upgrade is decided in ONE place, so the rule that
                    // seals an entry cannot be one thing here and another there.
                    val upgrade = StoreTransition.upgrade(
                        dek.bytes(),
                        source,
                        parsedEntries(source, fileBytes),
                    )

                    if (!upgrade.entries.containsKey(id.value)) {
                        throw LocalSecretStore.SecretStoreTamperException("Credential not found: ${id.value}")
                    }

                    // Serialize and encrypt the new credential
                    val credentialBytes = CredentialSerializer.serializeCredential(credential)
                    val kindId = CredentialKinds.idOf(credential)

                    // Update entries
                    upgrade.entries[id.value] = StoreTransition.seal(
                        dek.bytes(),
                        upgrade.header,
                        id,
                        credentialBytes,
                        kindId,
                    )

                    // Atomic write - always write header
                    val bytes = StoreTransition.encode(upgrade.header, upgrade.entries.values)

                    persistence.commit(
                        StoreTransition.requirePublishable(bytes, upgrade.migrated, dek.bytes()),
                    )
                } finally {
                    dek.wipe()
                }
            } finally {
                kek.wipe()
            }
        }
    }

    /**
     * Replaces the bytes of one secret, in the format the store writes.
     *
     * The bytes are wrapped as a [SecretText] and handed to [rotate],
     * the one authority that rotates a credential: it knows which
     * version the store is in, and it seals every entry under the
     * header the store is published with.
     *
     * A rotation needs a credential to rotate. A store that holds
     * none under that name is refused and nothing is written, so a
     * rotation never brings a credential into existence.
     *
     * @param id the credential identifier
     * @param newBytes the new secret bytes
     * @throws LocalSecretStore.CredentialsStoreEmptySecretException if
     *   newBytes is empty
     * @throws LocalSecretStore.SecretStoreTamperException if the store
     *   holds no credential under that name
     * @throws CredentialsStoreCommitException when the store could not
     *   be replaced. The store keeps the content it had.
     */
    fun rotateBytes(id: CredentialsId, newBytes: ByteArray) {
        requireOpen()
        if (newBytes.isEmpty()) throw LocalSecretStore.CredentialsStoreEmptySecretException()

        rotate(id, SecretText(id, CredentialScope.GLOBAL, newBytes))
    }
}
