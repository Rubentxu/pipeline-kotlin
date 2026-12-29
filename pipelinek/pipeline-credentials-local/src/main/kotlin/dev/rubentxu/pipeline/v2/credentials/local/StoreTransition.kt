package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.api.CredentialsStoreCommitException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import java.io.ByteArrayOutputStream

/**
 * The decisions a mutation makes about the store's contents.
 *
 * A transition takes the header the store carries now and the entries it
 * holds, and decides what the store will carry instead: which header it is
 * published under, which entries it holds under that header, and how each
 * new or migrated entry is sealed. It touches no file, takes no lock and
 * derives no key: given the data key, the source header and the parsed
 * entries, the result is a pure function of them, so the rule that decides
 * how an entry is sealed is stated once and cannot be one thing in `add`
 * and another in `rotate`.
 *
 * Turning the decision into bytes is [encode]; proving that the bytes open
 * under the header they would be published with, before they replace the
 * store, is [requirePublishable]. Putting the bytes in the store's place is
 * the persistence adapter's job, not this one's.
 */
internal object StoreTransition {

    /**
     * The store a mutation publishes: the header it will carry and the
     * entries it will hold under that header.
     *
     * @property header the header the store will carry once the mutation is done
     * @property entries the entries the store will hold under that header
     * @property migrated whether every one of those entries was sealed by this
     *   mutation, and so can be opened before the store replaces the one that
     *   is there
     */
    internal class Upgrade(
        val header: LocalSecretStore.StoreHeader,
        val entries: MutableMap<String, StoreEntry>,
        val migrated: Boolean,
    )

    /**
     * The upgrade of the store to the header it will carry.
     *
     * The header is built BEFORE anything is encrypted, because the AAD of an
     * entry carries the version of the header it lives under: an entry sealed
     * under one version and published under another cannot be opened by
     * anybody, and the store would answer with a diagnostic that blames
     * tampering for a mistake of its own.
     *
     * The legacy entries are re-sealed under the header the store will carry.
     * `add` and `rotate` both publish through here, so the rule that decides
     * how an entry is sealed is ONE rule and not two that can drift apart.
     *
     * @param dek the key that opens the entries
     * @param source the header the store carries now
     * @param existingEntries the entries the store holds now, parsed under
     *   the header they live under
     * @throws LocalSecretStore.SecretStoreTamperException when an entry of
     *   the legacy store does not open. The store is not migrated and keeps
     *   the content it had.
     */
    fun upgrade(
        dek: ByteArray,
        source: LocalSecretStore.StoreHeader,
        existingEntries: Map<String, StoreEntry>,
    ): Upgrade {
        val destination = source.copy(version = StoreCodec.VERSION_CURRENT)
        val sourceFormat = StoreCodec.of(source.version)
        val destinationFormat = StoreCodec.of(destination.version)
        val migrating = source.version != destination.version
        val entries: MutableMap<String, StoreEntry> = if (migrating) {
            existingEntries.mapValues { (entryId, entry) ->
                val id = CredentialsId.from(entryId)
                val plaintext = try {
                    AeadCipher.decrypt(dek, entry.sealed, sourceFormat.aad(source, id, entry.kindId))
                } catch (e: javax.crypto.AEADBadTagException) {
                    throw LocalSecretStore.SecretStoreTamperException(
                        "the v1 entry '${id.value}' does not open; the store was not migrated " +
                            "and keeps the content it had",
                        e,
                    )
                }
                // A v1 entry holds the secret itself; an entry of the current
                // format holds the credential in the canonical part form its
                // reader deserializes. The migration moves the secret from one
                // form to the other, so the entry reads back as the credential
                // it was instead of as a blob nobody can interpret.
                val canonical = CredentialSerializer.serializeCredential(
                    SecretText(id, CredentialScope.GLOBAL, plaintext),
                )
                StoreEntry(
                    id,
                    AeadCipher.encrypt(
                        dek,
                        canonical,
                        destinationFormat.aad(destination, id, CredentialKinds.SECRET_TEXT),
                    ),
                    CredentialKinds.SECRET_TEXT,
                )
            }.toMutableMap()
        } else {
            existingEntries.toMutableMap()
        }
        return Upgrade(destination, entries, migrating)
    }

    /**
     * One credential, sealed under the header the store will carry.
     *
     * The format of that header decides with what AAD the entry is sealed, so
     * the seal is the one the reader of the published store will expect.
     *
     * @param dek the key that seals the entry
     * @param header the header the store will carry
     * @param id the credential the entry belongs to
     * @param plaintext the credential in the canonical part form
     * @param kindId the kind of the credential
     * @return the sealed entry
     */
    fun seal(
        dek: ByteArray,
        header: LocalSecretStore.StoreHeader,
        id: CredentialsId,
        plaintext: ByteArray,
        kindId: Short,
    ): StoreEntry {
        val format = StoreCodec.of(header.version)
        return StoreEntry(
            id,
            AeadCipher.encrypt(dek, plaintext, format.aad(header, id, kindId)),
            kindId,
        )
    }

    /**
     * The bytes of a header and the entries it carries, in the framing of
     * the header's version.
     *
     * @param header the header the store will carry
     * @param entries the entries it will hold under that header
     * @return the bytes that replace the store file
     */
    fun encode(
        header: LocalSecretStore.StoreHeader,
        entries: Collection<StoreEntry>,
    ): ByteArray {
        val format = StoreCodec.of(header.version)
        val out = ByteArrayOutputStream()
        StoreCodec.writeHeader(out, header)
        for (entry in entries) {
            out.write(format.encode(entry))
        }
        return out.toByteArray()
    }

    /**
     * The bytes a mutation is about to publish, once they have been opened.
     *
     * An upgrade re-seals every entry the store will carry, so every entry
     * of these bytes was sealed by this mutation and every one of them can be
     * opened before they replace the store: a store that cannot be opened is
     * a store nobody can use, and a store that is half upgraded is worse than
     * one that was not upgraded at all.
     *
     * The entries are opened with the header the READER will read, taken from
     * the bytes that are about to be published and not from the header this
     * mutation built. The guarantee is that the file opens, and the reader
     * reads the file.
     *
     * @param bytes the bytes a mutation is about to publish
     * @param migrated whether every entry of those bytes was sealed by this
     *   mutation
     * @param dek the key that opens the entries
     * @return the same bytes, once they have been opened
     * @throws CredentialsStoreCommitException when the store would not open
     *   under the header it would be published with. The store keeps the
     *   content it had.
     */
    fun requirePublishable(bytes: ByteArray, migrated: Boolean, dek: ByteArray): ByteArray {
        if (!migrated) return bytes
        val published = StoreCodec.readHeader(bytes)
        val format = StoreCodec.of(published.version)
        for (entry in format.read(bytes).values) {
            try {
                AeadCipher.decrypt(dek, entry.sealed, format.aad(published, entry.id, entry.kindId))
            } catch (e: javax.crypto.AEADBadTagException) {
                throw CredentialsStoreCommitException(
                    "the migrated store does not open: the entry '${entry.id.value}' cannot be " +
                        "read under the header it would be published with; the store keeps the " +
                        "content it had",
                    e,
                )
            }
        }
        return bytes
    }
}
