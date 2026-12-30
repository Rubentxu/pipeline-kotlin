package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.api.CredentialsStoreProjectionException
import dev.rubentxu.pipeline.v2.credentials.api.LinkedSecretReferenceNotFoundException
import dev.rubentxu.pipeline.v2.credentials.api.LinkedSecretReferenceTypeMismatchException
import dev.rubentxu.pipeline.v2.credentials.api.SecretStore
import dev.rubentxu.pipeline.v2.credentials.api.SecretStoreTamperException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.credentials.Certificate
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretFile
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.Zip
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local credential store using envelope encryption.
 * ## Design (— rung ii)
 * - KEK derives from passphrase via Argon2id under the parameters the header persists (floor: m≥19456 KiB, t≥2, p≥1)
 * - DEK is random 256-bit, wrapped by KEK (envelope tier ii)
 * Per-entry: with random 96-bit nonce + AAD
 * - AAD = magic ‖ version ‖ kdfParams ‖ credentialId (anti-rename/swap)
 * - re-Argon2id only on unlock, never on every put
 * ## The commit
 * A mutation writes a temporary file with a name of its own and replaces the
 * store with it. The replacement is atomic where the filesystem offers it,
 * and a replacement that does not happen is REPORTED: a mutation that says it
 * worked has changed the file. Two writers of the same store wait for each
 * other, in this process and in another one.
 * ## What this class owns, and what it does not
 * This class owns the operations a caller asks of it, and delegates
 * the session — the passphrase, the keys it derives and their wiping
 * — to [StoreSession], and the entry tramo — from an identifier and
 * the opened session to the credential, handle or metadata it names
 * — to [EntryAccess]. How the file is read,
 * locked and replaced is the persistence adapter's ([StorePersistence]); what
 * a mutation decides — the header it publishes, the entries it carries and how
 * they are sealed — is the transition's ([StoreTransition]). It does NOT own
 * the format: which version the file is in, how an entry is framed, with what
 * AAD it is sealed and what its bytes mean once they are open are properties
 * of the VERSION, and [StoreCodec] is where the version lives. How the
 * encoded bytes become a header — or a refusal — is [SecretEnvelope]'s
 * verdict, which this class only raises.
 * ## The session
 * A session of credentials has an end, and the end is visible.
 * - The store keeps NO decrypted key between operations. The key that opens
 *   the entries is derived and unwrapped by the operation that needs it, and it
 *   dies with that operation, even when the operation fails. What the store
 *   remembers between operations is the FACT that the passphrase was accepted.
 * - [close] is idempotent, wipes the passphrase it was given, and leaves the
 *   store in a state it does not leave: every later operation is refused,
 *   naming that state. A store that answers after its close is a store whose
 *   passphrase was destroyed and whose answers still come out.
 * - The refusal never blames the operator for a mistake of the product.
 * ## File Format
 * ```
 * Header (74 bytes, the same layout in every version):
 *   magic: 4 bytes ("PKCR")
 *   version: 2 bytes LE (1 or 2)
 *   argon2_m: 4 bytes LE (KiB)
 *   argon2_t: 4 bytes LE (iterations)
 *   argon2_p: 4 bytes LE (parallelism)
 *   salt: 16 bytes
 *   wrappedDek: 40 bytes (RFC 3394 output for 32-byte DEK)
 * Entry (repeated):
 *   idLen: 2 bytes LE
 *   credentialId: UTF-8 bytes
 *   kind: 2 bytes LE            -- only in version 2
 *   plaintextLen: 4 bytes LE
 *   nonce: 12 bytes
 *   ciphertext: variable
 *   tag: 16 bytes
 * ```
 * Version 1 holds one secret per entry, and the secret IS the bytes of the
 * entry. Version 2 holds a credential in the canonical part form, and its
 * seal carries the kind of that credential.
*/
class LocalSecretStore(
    private val file: Path,
    passphrase: CharArray,
    committer: StoreCommit = AtomicStoreCommit,
    permissions: CredentialStorePermissionGuard = PosixCredentialStorePermissionGuard,
) : SecretStore {

    /**
     * The session owning the passphrase, its acceptance, its closure
     * and every buffer it holds; this store only delegates to it.
     */
    private val session = StoreSession(passphrase)

    /**
     * How many secret buffers this store holds open right now.
     *
     * It counts and nothing else. No buffer is skipped, delayed or made
     * cheaper because of it. It is what lets a caller see that an operation
     * ended with no key left behind, without reaching into the private fields
     * of the store.
     */
    internal val liveSecretBuffers: Int get() = session.liveSecretBuffers

    /**
     * How many times this store derived a key from the passphrase.
     *
     * The derivation is the expensive half of opening a store: Argon2id over
     * nineteen mebibytes of memory, twice. The number of derivations an
     * operation performs IS its cost, so an operation that walks a chain of
     * linked secrets and derives once per hop pays that cost once per hop.
     * This counter is what makes the difference visible instead of argued.
     *
     * It counts and nothing else. No derivation is skipped, delayed or made
     * cheaper because of it.
     */
    internal val passphraseValidations get() = session.passphraseValidations

    /**
     * How many times this store's file was read.
     *
     * Every read of the store file goes through one place, so this counts
     * all of them: the reads that answer a question and the reads that
     * write one back. A chain of linked secrets is answered against ONE
     * view of the store, so the number of reads does not grow with the
     * length of the chain.
     *
     * It counts and nothing else. No read is skipped, delayed or made
     * cheaper because of it.
     */
    internal val storeReads = AtomicInteger()

    /**
     * How many times the data key was unwrapped to answer a question.
     *
     * The unwrap is the step that turns the passphrase into the key that
     * opens the entries. A chain of linked secrets unwraps once, not once
     * per hop.
     *
     * It counts and nothing else. No unwrap is skipped, delayed or made
     * cheaper because of it.
     */
    internal val keyUnwraps get() = session.keyUnwraps

    /**
     * How many times the entries of the store file were parsed to answer a
     * question.
     *
     * A chain of linked secrets is answered against ONE parsing of the
     * entries, not one per hop.
     *
     * It counts and nothing else. No parse is skipped, delayed or made
     * cheaper because of it.
     */
    internal val entryParses get() = session.entryParses

    /**
     * The adapter that reads, locks and replaces this store's file.
     *
     * The store hands it the counter, so every read of the file is counted in
     * the one place the counter above describes, whoever performs the read.
     */
    private val persistence = StorePersistence(file, committer, permissions) {
        storeReads.incrementAndGet()
    }

    /**
     * The entry access this store delegates its entry tramo to.
     *
     * The store hands it resources already opened by their owners — the
     * persistence adapter, the session's open check, a snapshot, the
     * validated bytes, and the session's key derivation and buffering —
     * and keeps the passphrase, the lock outside the write it publishes
     * and the lifetime of every snapshot it opens.
     */
    private val entryAccess = EntryAccess(
        persistence = persistence,
        requireOpen = { requireOpen() },
        snapshot = { snapshot() },
        validatedBytes = {
            if (!persistence.hasContent()) {
                null
            } else {
                persistence.read().also { validatePassphrase(it) }
            }
        },
        deriveKek = { header -> deriveKek(header) },
        secret = { bytes -> secret(bytes) },
        parsedEntries = { source, fileBytes -> parsedEntries(source, fileBytes) },
    )

    /**
     * Derives the key that wraps this store's data key, as a buffer this store
     * owns, under the parameters [header] persisted.
     *
     * Every derivation this store performs goes through here, so the counter
     * above counts all of them and not only the ones somebody remembered to
     * count. The key comes back in a buffer, because a key that nobody owns is
     * a key nobody wipes.
     */
    private fun deriveKek(header: StoreHeader): SecretBuffer = session.deriveKek(header)

    /**
     * Takes ownership of a secret buffer.
     *
     * The store holds the buffer while it lives and lets it go when it is
     * wiped, so that what the store holds and what it has wiped are the same
     * count.
     */
    private fun secret(bytes: ByteArray): SecretBuffer = session.secret(bytes)

    /**
     * Refuses an operation asked of a store that has been closed.
     *
     * The session of a store ends when it is closed, and a store that keeps
     * answering after its close would answer with a passphrase it no longer
     * has. The refusal names the state and no secret.
     *
     * @throws SecretStoreClosedException when this store has been closed
     */
    private fun requireOpen() = session.requireOpen()

    /**
     * Checks that this passphrase is the one that opens this store.
     *
     * A store that holds something is sealed with a key that only the right
     * passphrase can unwrap, and unwrapping it is the only way to know that the
     * passphrase is right. A store that holds nothing has nothing to check.
     *
     * @throws SecretStoreClosedException when this store has been closed
     * @throws SecretStorePassphraseMismatchException if the passphrase does not
     *   match the store
     */
    fun verifyPassphrase() {
        requireOpen()
        if (!persistence.hasContent()) return
        validatePassphrase(persistence.read())
    }

    /**
     * Checks that the passphrase opens this store, and forgets the key it used.
     *
     * The key that wraps the data key is derived and the data key is unwrapped:
     * that unwrap IS the proof that the passphrase is the right one. Neither key
     * is kept. What the store remembers is that the passphrase was accepted, so
     * that a second operation does not pay for the derivation again, and the key
     * that opens the entries is derived again by the operation that needs it.
     *
     * @param fileBytes the bytes of the store file
     * @throws SecretStorePassphraseMismatchException when the passphrase does not
     *   match the store
     */
    private fun validatePassphrase(fileBytes: ByteArray) = session.validatePassphrase(fileBytes)

    /**
     * Takes the snapshot this operation works on.
     *
     * The file is read once and the passphrase is validated once. The
     * derivation is the expensive half of opening a store -- Argon2id over
     * nineteen mebibytes, twice -- and an operation that derives once per hop
     * of a chain pays that cost once per hop.
     */
    private fun snapshot(): StoreSession.Snapshot {
        if (!persistence.exists()) {
            throw SecretStoreTamperException("Store file does not exist")
        }
        return session.snapshot(persistence.read())
    }

    /**
     * Header data for the store.
*/
    data class StoreHeader(
        val magic: ByteArray,
        val version: Short,
        val kdfM: Int,
        val kdfT: Int,
        val kdfP: Int,
        val kdfSalt: ByteArray,
        val wrappedDek: ByteArray,
    )

    companion object {
        /** OWASP floor KDF params (2023 recommendation) */
        const val OWASP_M = CredentialCrypto.OWASP_M  // KiB
        const val OWASP_T = CredentialCrypto.OWASP_T  // iterations
        const val OWASP_P = CredentialCrypto.OWASP_P  // parallelism
        const val SALT_SIZE = StoreCodec.SALT_SIZE
        const val DEK_SIZE = CredentialCrypto.DEK_SIZE
        // (RFC 3394) output = input + 8 bytes (64-bit IV/wrap vector)
        const val WRAPPED_DEK_SIZE = CredentialCrypto.WRAPPED_DEK_SIZE  // = 40 bytes

        /**
         * Reads the header from a file path.
         * Accessible as LocalSecretStore.readHeader(path)
*/
        fun readHeader(file: Path): StoreHeader {
            val bytes = Files.readAllBytes(file)
            return SecretEnvelope.decode(bytes).headerOrRefuse()
        }
    }

    /**
     * Exception thrown when an operation is asked of a store that has been
     * closed.
     *
     * The message says what happened, because a store that answered a closed
     * session with a passphrase mismatch would blame the operator for a
     * mistake of the product: the passphrase was destroyed by the close.
    */
    class SecretStoreClosedException(message: String) : IllegalStateException(message)

    /**
     * Exception thrown when the store file is corrupted or tampered.
    */
    class SecretStoreTamperException(message: String, cause: Throwable? = null) :
        dev.rubentxu.pipeline.v2.credentials.api.SecretStoreTamperException(message, cause)

    /**
     * Exception thrown when the passphrase is incorrect.
     *
     * The message says what happened, because "a passphrase is required" would
     * send the operator looking for a variable they already set.
*/
    class SecretStorePassphraseMismatchException :
        dev.rubentxu.pipeline.v2.credentials.api.SecretStorePassphraseMismatchException(
            "the passphrase does not match the store"
        )

    /**
     * Exception thrown when no passphrase is available.
*/
    class CredentialsStorePassphraseUnavailableException(message: String) :
        dev.rubentxu.pipeline.v2.credentials.api.CredentialsStorePassphraseUnavailableException(message)

    /**
     * Exception thrown when a secret is empty.
*/
    class CredentialsStoreEmptySecretException :
        dev.rubentxu.pipeline.v2.credentials.api.CredentialsStoreEmptySecretException(
            "Cannot store empty secret"
        )

    /**
     * Exception thrown when POSIX permissions cannot be enforced.
*/
    class CredentialsStorePosixPermissionsException(message: String) :
        dev.rubentxu.pipeline.v2.credentials.api.CredentialsStorePosixPermissionsException(message)

    init {
        enforcePermissions()
    }

    /**
     * Makes this store's file and directory safe to hold secrets, or refuses
     * to open the store.
     *
     * The guard owns the directory's creation as well as its permissions: a
     * directory the store created with the platform's default permissions is
     * a directory the whole machine can list, and the store that made it is
     * the one that has to fix it.
     *
     * The refusal is the store's OWN: the guard speaks about the platform and
     * the store speaks about itself, and the operator gets one exception that
     * names the file whose secrets are at stake. A store whose permissions
     * cannot be guaranteed does not open, because a store that opens without
     * that promise is a store holding secrets nobody has promised to protect.
    */
    private fun enforcePermissions() {
        try {
            persistence.enforcePermissions()
        } catch (e: dev.rubentxu.pipeline.v2.credentials.api.CredentialsStorePosixPermissionsException) {
            throw CredentialsStorePosixPermissionsException(
                e.message ?: "the credential store at $file cannot hold its secrets with safe " +
                    "permissions",
            )
        } catch (e: Exception) {
            throw CredentialsStorePosixPermissionsException(
                "the credential store at $file cannot hold its secrets with safe permissions: " +
                    "${e.message}",
            )
        }
    }

    /**
     * Stores bytes as ONE secret, in the format the store writes.
     *
     * The bytes are wrapped as a [SecretText] and handed to [add], which is
     * the one authority that writes this store: it knows which version the
     * store is in, and it seals every entry under the header the store is
     * published with. A store that holds the legacy format is migrated by
     * that write, so the store this leaves behind is in the current format
     * and holds every credential it held before.
     *
     * @param id The credential ID
     * @param bytes The secret bytes
     * @throws CredentialsStoreEmptySecretException if bytes is empty
     * @throws CredentialsStoreCommitException when the store could not be
     *   replaced. The store keeps the content it had.
     */
    override fun put(id: CredentialsId, bytes: ByteArray) = entryAccess.put(id, bytes)

    /**
     * Stores a typed credential in v2 format
     * On first add to a v1 file: migrates existing v1 entries to v2.
     * @throws CredentialsStoreCommitException when the store could not be
     *   replaced, or when the migrated store would not open. The store keeps
     *   the content it had.
     * @throws SecretStoreTamperException when an entry of the v1 store does
     *   not open. The store is not migrated and keeps the content it had.
*/
    override fun add(id: CredentialsId, credential: Credential) = entryAccess.add(id, credential)

    /**
     * Retrieves a typed credential
     * The format of the header decides how the entry is opened and what it
     * holds; this method does not decide which format that is.
*/
    override fun get(id: CredentialsId): Credential = entryAccess.get(id)

    /**
     * Retrieves a credential as a [SecretHandle].
     *
     * The handle carries the SECRET of the credential and nothing else. What
     * the open bytes of an entry MEAN is a property of the version of the
     * format, and the format is the one that says it: a legacy entry holds
     * the secret itself, and an entry of the current format holds the
     * credential in the store's canonical form, which is NOT the secret -- it
     * carries the part count, the part names and their lengths.
     *
     * Only a credential that IS one secret -- a SecretText -- is delivered as
     * its own bytes; every other kind is refused, because a single opaque
     * value cannot say which of its parts it carries. The caller that wants
     * one part asks for it by name, and the caller that wants the credential
     * asks for it typed.
     *
     * @param id The credential ID
     * @return [SecretHandle] wrapping the secret bytes
     * @throws SecretStoreTamperException if the credential is not there, or
     *   the store has been tampered with
     * @throws CredentialsStoreProjectionException if the credential is not a
     *   single secret
*/
    override fun getAsSecretHandle(id: CredentialsId): SecretHandle =
        entryAccess.getAsSecretHandle(id)

    /**
     * Retrieves a specific part of a multipart credential as a SecretHandle.
     * For file-based kinds (SecretFile, Certificate, Zip), this returns the raw part bytes.
     * For LinkedSecretRef parts, this resolves the reference and returns the SecretText part
     * of the referenced credential.
     * @param id The credential ID
     * @param partName The name of the part to retrieve (e.g., "password", "privateKey")
     * @return SecretHandle wrapping the part bytes
     * @throws LinkedSecretReferenceNotFoundException if the credential or referenced credential does not exist
     * @throws LinkedSecretReferenceTypeMismatchException if the referenced credential is not SecretText
     * @throws SecretStoreTamperException if the credential is tampered
*/
    override fun getAsHandle(id: CredentialsId, partName: String): SecretHandle =
        entryAccess.getAsHandle(id, partName)

    /**
     * Lists all credential IDs in the store.
     * @return List of credential IDs (never returns values)
     * @throws SecretStorePassphraseMismatchException if the passphrase does not
     *   match the store: asking what a store holds is asking it to open, and a
     *   passphrase that does not match gets an answer, not a list
*/
    override fun list(): List<CredentialsId> = entryAccess.list()

    /**
     * The metadata of every credential in the store, without opening any of
     * them.
     *
     * The kind of an entry travels in clear in the framing of the current
     * format — and is derived for the legacy one, whose entries hold one
     * secret — so answering who is there never needs the key that opens the
     * values, and never decrypts a secret to describe it. The passphrase is
     * still checked, exactly as [list] checks it: asking what a store holds
     * is asking it to open, and a passphrase that does not match gets an
     * answer, not an inventory.
     *
     * @return the metadata of the stored credentials, ordered by identifier
     * @throws SecretStorePassphraseMismatchException if the passphrase does not
     *   match the store
     */
    internal fun listMetadata(): List<CredentialMetadata> = entryAccess.listMetadata()

    /**
     * Removes a credential.
     * @param id The credential ID to remove
     * @throws SecretStorePassphraseMismatchException if the passphrase does not
     *   match the store. The key is the authorization to change what is inside,
     *   so it is checked before anything is written: a passphrase that does not
     *   match leaves the store exactly as it was.
     * @throws CredentialsStoreCommitException when the store could not be
     *   replaced. The store keeps the content it had.
*/
    override fun remove(id: CredentialsId) {
        requireOpen()
        persistence.withExclusiveLock {
            if (!persistence.hasContent()) return
            val fileBytes = persistence.read()
            validatePassphrase(fileBytes)
            val hdr = readHeader(fileBytes)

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
     * Re-encrypts a credential with new bytes, preserving the DEK.
     * Replaces the existing credential with a new one of the same ID but new content.
     * Uses the same DEK (from the store header) to re-encrypt the new credential.
     * This preserves the ability to decrypt existing entries while updating the credential.
     * @param id The credential ID (must already exist)
     * @param credential The new typed credential to store
     * @throws SecretStoreTamperException if the credential doesn't exist, or
     *   when an entry of the v1 store does not open. The store is not
     *   migrated and keeps the content it had.
     * @throws CredentialsStoreCommitException when the store could not be
     *   replaced, or when the migrated store would not open. The store keeps
     *   the content it had.
*/
    override fun rotate(id: CredentialsId, credential: Credential) {
        requireOpen()
        persistence.withExclusiveLock {
            if (!persistence.exists()) {
                throw SecretStoreTamperException("Store file does not exist")
            }
            if (!persistence.hasContent()) {
                throw SecretStoreTamperException("Credential not found: ${id.value}")
            }

            val fileBytes = persistence.read()
            val source = readHeader(fileBytes)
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
                        throw SecretStoreTamperException("Credential not found: ${id.value}")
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
     * Replaces the bytes of ONE secret, in the format the store writes.
     *
     * The bytes are wrapped as a [SecretText] and handed to [rotate], which
     * is the one authority that writes this store: it knows which version the
     * store is in, and it seals every entry under the header the store is
     * published with. A store that holds the legacy format is migrated by
     * that write.
     *
     * A rotation needs a credential to rotate. A store that holds none under
     * that name is refused and nothing is written, so a rotation never
     * brings a credential into existence.
     *
     * @param id The credential ID
     * @param newBytes The new secret bytes
     * @throws CredentialsStoreEmptySecretException if newBytes is empty
     * @throws SecretStoreTamperException if the store holds no credential
     *   under that name
     * @throws CredentialsStoreCommitException when the store could not be
     *   replaced. The store keeps the content it had.
     */
    override fun rotateBytes(id: CredentialsId, newBytes: ByteArray) {
        requireOpen()
        if (newBytes.isEmpty()) throw CredentialsStoreEmptySecretException()

        rotate(id, SecretText(id, CredentialScope.GLOBAL, newBytes))
    }

    /**
     * Closes the store, wiping the passphrase and every key it holds.
     *
     * The close is idempotent: closing a closed store is not an error, and the
     * second close does not wipe anything twice. The store stays closed: every
     * later operation is refused, naming that state, because a store that
     * answers after its close answers with a passphrase it no longer has.
     *
     * The passphrase that is wiped is the one the caller gave: it is the same
     * array, so the caller can see that it is gone.
    */
    override fun close() {
        session.close()
    }

    // === Private helpers ===

    /**
     * The entries a mutation starts from, parsed under the header they live
     * under.
     *
     * A store with no file, or with a header and nothing under it, starts
     * from no entries; any other store is read in the framing of the version
     * its header declares. What the mutation decides from these entries is
     * the transition's; parsing them out of the file bytes is reading.
     *
     * @param source the header the store carries now
     * @param fileBytes the bytes of the store file, or null when there is none
     * @return the entries the store holds now
     */
    private fun parsedEntries(source: StoreHeader, fileBytes: ByteArray?): Map<String, StoreEntry> =
        if (fileBytes == null || fileBytes.size <= StoreCodec.HEADER_SIZE) {
            emptyMap()
        } else {
            StoreCodec.of(source.version).read(fileBytes)
        }

    private fun readHeader(bytes: ByteArray): StoreHeader =
        SecretEnvelope.decode(bytes).headerOrRefuse()

}
