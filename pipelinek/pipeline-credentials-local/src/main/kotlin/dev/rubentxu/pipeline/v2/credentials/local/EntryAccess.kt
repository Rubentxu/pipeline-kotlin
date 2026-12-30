package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.credentials.api.CredentialsStoreProjectionException
import dev.rubentxu.pipeline.v2.credentials.api.LinkedSecretReferenceNotFoundException
import dev.rubentxu.pipeline.v2.credentials.api.LinkedSecretReferenceTypeMismatchException
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.credentials.Certificate
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.SecretFile
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import dev.rubentxu.pipeline.v2.domain.credentials.SshPrivateKey
import dev.rubentxu.pipeline.v2.domain.credentials.UsernameColonPassword
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePassword
import dev.rubentxu.pipeline.v2.domain.credentials.Zip
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * The entry access of a credential store: from an entry identifier and
 * the session the owner opened, to the credential, the handle or the
 * metadata that identifier names.
 *
 * The owner keeps what this class must not own: the passphrase and its
 * session, the file and its lock and where a mutation is published, and
 * the lifetime of every key and snapshot. What the owner hands over is
 * narrow and already open — a snapshot to read against, the store bytes
 * once the passphrase has accepted them, the derivation and buffering
 * of keys, and the entries a mutation starts from — and this class
 * performs the tramo the contract names: looking the entry up, opening
 * its seal under the format of its header, projecting it to a credential
 * or a handle, walking a linked chain one view deep, and listing what
 * is there without opening it. A refusal raised inside the tramo is
 * translated here, next to the effect that failed, into the type the
 * owner's contract publishes, and no refusal carries a secret value.
 *
 * An entry is stored, a credential is resolved and a credential may
 * carry a linked reference: those three are kept apart. Storing seals
 * the canonical bytes, resolving opens them and reads what they mean in
 * the format of their header, and a linked reference is followed
 * through the one opened view until the secret text at the end of the
 * chain. Material opened for one answer lives only for that answer:
 * the snapshot that holds it is closed by the operation that asked.
 *
 * @param persistence the adapter that reads, locks and replaces the file
 * @param requireOpen refuses when the owner's session has been closed
 * @param snapshot opens the store as one read operation sees it
 * @param validatedBytes the store bytes once the passphrase accepted
 *   them, or null when the store holds nothing
 * @param deriveKek derives the wrapping key under a header, as a buffer
 *   the session owns
 * @param secret takes ownership of a key buffer for the session
 * @param parsedEntries the entries a mutation starts from, parsed under
 *   the header they live under
 */
internal class EntryAccess(
    private val persistence: StorePersistence,
    private val requireOpen: () -> Unit,
    private val snapshot: () -> StoreSession.Snapshot,
    private val validatedBytes: () -> ByteArray?,
    private val deriveKek: (LocalSecretStore.StoreHeader) -> SecretBuffer,
    private val secret: (ByteArray) -> SecretBuffer,
    private val parsedEntries: (LocalSecretStore.StoreHeader, ByteArray?) -> Map<String, StoreEntry>,
) {
    private val secureRandom = SecureRandom()

    /**
     * Stores bytes as one secret, in the format the store writes.
     *
     * The bytes are wrapped as a [SecretText] and handed to [add], the
     * one authority that writes an entry: it knows which version the
     * store is in, and it seals every entry under the header the store
     * is published with.
     *
     * @param id the credential identifier
     * @param bytes the secret bytes
     * @throws LocalSecretStore.CredentialsStoreEmptySecretException if
     *   bytes is empty
     */
    fun put(id: CredentialsId, bytes: ByteArray) {
        requireOpen()
        if (bytes.isEmpty()) throw LocalSecretStore.CredentialsStoreEmptySecretException()
        add(id, SecretText(id, CredentialScope.GLOBAL, bytes))
    }

    /**
     * Stores a typed credential in the current format.
     *
     * On a first add to a legacy file the existing entries are migrated
     * by the same write, so the store left behind is in the current
     * format and holds every credential it held before. The write runs
     * under the owner's lock and is published through the owner's
     * adapter: a failure to publish leaves the store as it was.
     *
     * @param id the credential identifier
     * @param credential the typed credential to store
     */
    fun add(id: CredentialsId, credential: Credential) {
        requireOpen()
        persistence.withExclusiveLock {
            val source = persistence.loadOrCreateHeader()
            val kek = deriveKek(source)
            try {
                val dek = secret(
                    if (source.wrappedDek.contentEquals(ByteArray(CredentialCrypto.WRAPPED_DEK_SIZE))) {
                        ByteArray(CredentialCrypto.DEK_SIZE).also { secureRandom.nextBytes(it) }
                    } else {
                        CredentialCrypto.unwrapDek(kek.bytes(), source.wrappedDek)
                    },
                )
                try {
                    val credentialBytes = CredentialSerializer.serializeCredential(credential)
                    val kindId = CredentialKinds.idOf(credential)
                    val existingBytes = if (persistence.hasContent()) persistence.read() else null
                    val upgrade = StoreTransition.upgrade(
                        dek.bytes(),
                        source,
                        parsedEntries(source, existingBytes),
                    )
                    upgrade.entries[id.value] = StoreTransition.seal(
                        dek.bytes(),
                        upgrade.header,
                        id,
                        credentialBytes,
                        kindId,
                    )
                    val publishedHeader = upgrade.header.copy(
                        wrappedDek = CredentialCrypto.wrapDek(kek.bytes(), dek.bytes()),
                    )
                    val bytes = StoreTransition.encode(publishedHeader, upgrade.entries.values)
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
     * Retrieves a typed credential.
     *
     * The format of the header decides how the entry is opened and what
     * it holds; this access does not decide which format that is.
     *
     * @param id the credential identifier
     * @return the typed credential
     * @throws LocalSecretStore.SecretStoreTamperException if the
     *   credential is not there or its seal does not open
     */
    fun get(id: CredentialsId): Credential {
        requireOpen()
        val opened = snapshot()
        try {
            val hdr = opened.header
            val dek = opened.dek()
            val entry = opened.entries()[id.value]
                ?: throw LocalSecretStore.SecretStoreTamperException("Credential not found: ${id.value}")
            val format = StoreCodec.of(hdr.version)
            return format.credential(entry, openEntry(entry, hdr, id, format, dek), id)
        } finally {
            opened.close()
        }
    }

    /**
     * The bytes of one entry, once they are open.
     *
     * The AAD comes from the format of the header the entry lives under,
     * so the seal that opens the entry is the one that version seals
     * with, and a seal that does not open is raised here as tamper.
     *
     * @param entry the entry to open
     * @param header the header the entry lives under
     * @param id the credential the entry belongs to
     * @param format the format of the header
     * @param dek the key that opens the entries
     * @return the bytes of the entry
     * @throws LocalSecretStore.SecretStoreTamperException when the seal
     *   does not open
     */
    internal fun openEntry(
        entry: StoreEntry,
        header: LocalSecretStore.StoreHeader,
        id: CredentialsId,
        format: StoreFormat,
        dek: ByteArray,
    ): ByteArray = try {
        AeadCipher.decrypt(dek, entry.sealed, format.aad(header, id, entry.kindId))
    } catch (e: javax.crypto.AEADBadTagException) {
        throw LocalSecretStore.SecretStoreTamperException("Tamper detected for credential: ${id.value}", e)
    }

    /**
     * Retrieves a credential as a [SecretHandle].
     *
     * The handle carries the secret of the credential and nothing else.
     * Only a credential that is one secret — a [SecretText] — is
     * delivered as its own bytes; every other kind is refused, because
     * a single opaque value cannot say which of its parts it carries.
     *
     * @param id the credential identifier
     * @return a handle wrapping the secret bytes
     * @throws LocalSecretStore.SecretStoreTamperException if the
     *   credential is not there or the store has been tampered with
     * @throws CredentialsStoreProjectionException if the credential is
     *   not a single secret
     */
    fun getAsSecretHandle(id: CredentialsId): SecretHandle {
        requireOpen()
        val opened = snapshot()
        try {
            val hdr = opened.header
            // The lookup comes before the key is unwrapped, so a store
            // that does not hold the credential answers that it is not
            // there even when the passphrase is wrong.
            val entry = opened.entries()[id.value]
                ?: throw LocalSecretStore.SecretStoreTamperException("Credential not found: ${id.value}")
            val dek = opened.dek()
            val format = StoreCodec.of(hdr.version)
            val plaintext = openEntry(entry, hdr, id, format, dek)
            val credential = format.credential(entry, plaintext, id)
            return when (credential) {
                is SecretText -> SecretHandle.secret(credential.bytes)
                is UsernamePassword,
                is SshPrivateKey,
                is SecretFile,
                is Certificate,
                is Zip,
                is UsernameColonPassword,
                -> throw CredentialsStoreProjectionException(
                    id,
                    credential::class.simpleName ?: "an unrecognised credential kind",
                )
            }
        } finally {
            opened.close()
        }
    }

    /**
     * Retrieves one named part of a credential as a [SecretHandle].
     *
     * A part that names a linked reference is resolved through the one
     * opened view until the secret text at the end of the chain.
     *
     * @param id the credential identifier
     * @param partName the part to retrieve, for example "password"
     * @return a handle wrapping the part bytes
     * @throws LinkedSecretReferenceNotFoundException if the credential
     *   or the referenced credential does not exist
     * @throws LinkedSecretReferenceTypeMismatchException if the
     *   referenced credential is not secret text
     * @throws LocalSecretStore.SecretStoreTamperException if the
     *   credential is tampered
     */
    fun getAsHandle(id: CredentialsId, partName: String): SecretHandle {
        requireOpen()
        val opened = snapshot()
        try {
            val hdr = opened.header
            val dek = opened.dek()
            val format = StoreCodec.of(hdr.version)
            // A format whose entries have no part by name says so before
            // the credential is looked up.
            val refusal = format.partsRefusal()
            if (refusal != null) throw LocalSecretStore.SecretStoreTamperException(refusal)
            val entry = opened.entries()[id.value]
                ?: throw LocalSecretStore.SecretStoreTamperException("Credential not found: ${id.value}")
            val plaintext = openEntry(entry, hdr, id, format, dek)
            return LinkedSecretResolver(hdr, format, { opened.dek() }, { opened.entries() })
                .extract(plaintext, entry.kindId, id, partName, mutableSetOf(id))
        } finally {
            opened.close()
        }
    }

    /**
     * Lists every credential identifier in the store.
     *
     * Only identifiers are answered, never values, and no entry is
     * opened to answer: the passphrase check the owner performed on
     * the bytes is the authorization to say what is there.
     *
     * @return the identifiers of the stored credentials
     */
    fun list(): List<CredentialsId> {
        requireOpen()
        val fileBytes = validatedBytes() ?: return emptyList()
        val hdr = SecretEnvelope.decode(fileBytes).headerOrRefuse()
        return StoreCodec.of(hdr.version).read(fileBytes).keys.map { CredentialsId.from(it) }
    }

    /**
     * The metadata of every credential, without opening any of them.
     *
     * The kind of an entry travels in clear in the framing, so answering
     * who is there never needs the key that opens the values; the
     * sealed bytes are never opened here.
     *
     * @return the metadata of the stored credentials, ordered by
     *   identifier
     */
    fun listMetadata(): List<CredentialMetadata> {
        requireOpen()
        val fileBytes = validatedBytes() ?: return emptyList()
        val hdr = SecretEnvelope.decode(fileBytes).headerOrRefuse()
        return StoreCodec.of(hdr.version).read(fileBytes).values
            .map { entry ->
                CredentialMetadata(
                    id = entry.id.value,
                    kind = CredentialKinds.nameOf(entry.kindId) ?: "Unknown",
                    scope = CredentialScope.GLOBAL.name,
                    state = "present",
                )
            }
            .sortedBy { it.id }
    }
}

/**
 * The walk over a chain of linked secrets.
 *
 * A chain is a credential whose part refers to another credential, which may
 * refer to another one. This walk follows those references until it reaches
 * the secret text at the end of the chain, and it refuses the chains that
 * close on themselves and the chains that are deeper than the cap.
 *
 * The walk reads ONE view of the store: the header, the key and the entries
 * it is given come from the same opening of the store, so the chain is
 * answered against the store as it was when the operation started, and the
 * passphrase is validated once and not once per hop. What each hop is,
 * [LinkedReference] decides from the facts already read; this walk
 * performs the effect the decision names.
 */
private class LinkedSecretResolver(
    private val header: LocalSecretStore.StoreHeader,
    private val format: StoreFormat,
    private val dek: () -> ByteArray,
    private val entries: () -> Map<String, StoreEntry>,
) : LinkedSecretWalker {
    /**
     * Extracts a named part from deserialized credential bytes using the canonical part format.
     * Format per part: [nameLen:1][name][len:4 BE][bytes]
     * After reading nameLen and name, position is at len(4). We must also skip len to reach bytes.
    */
    override fun extract(
        plaintext: ByteArray,
        kindId: Short,
        id: CredentialsId,
        partName: String,
        visited: MutableSet<CredentialsId>,
        ): SecretHandle = try {
        readPart(plaintext, kindId, partName, visited)
    } catch (e: CredentialPartReader.MalformedEnvelopeException) {
        // The reader reports a malformed envelope; callers of the store catch
        // SecretStoreTamperException, which stays the public type.
        throw LocalSecretStore.SecretStoreTamperException(e.message ?: "Malformed envelope", e)
    }

    /** Runs a reader operation and re-raises its envelope failure as a tamper. */
    private inline fun <T> envelope(block: () -> T): T =
        try {
            block()
        } catch (e: CredentialPartReader.MalformedEnvelopeException) {
            throw LocalSecretStore.SecretStoreTamperException(e.message ?: "Malformed envelope", e)
        }

    private fun readPart(
        plaintext: ByteArray,
        kindId: Short,
        partName: String,
        visited: MutableSet<CredentialsId>,
        ): SecretHandle {
        val buf = CredentialPartReader.bufferOver(plaintext)
        return when (kindId) {
            CredentialKinds.SECRET_TEXT -> {
                if (!LinkedReference.isSecretTextValuePart(partName)) {
                    throw envelope { CredentialPartReader.notFound(partName, "SecretText") }
                }
                buf.get().toInt() // partCount
                SecretHandle.secret(CredentialPartReader.readInlinePart(buf, 0))
            }
            CredentialKinds.USERNAME_PASSWORD -> {
                buf.get().toInt() // partCount
                SecretHandle.secret(CredentialPartReader.readPositionalPart(buf, partName, "UsernamePassword", "username" to 0, "password" to 1))
            }
            CredentialKinds.SSH_PRIVATE_KEY -> {
                buf.get().toInt() // partCount
                when (partName) {
                    "username", "privateKey" ->
                        SecretHandle.secret(CredentialPartReader.readPositionalPart(buf, partName, "SshPrivateKey", "username" to 0, "privateKey" to 1))
                    "passphrase" -> {
                        CredentialPartReader.skipPart(buf) // skip username part
                        CredentialPartReader.skipPart(buf) // skip privateKey part
                        val refId = CredentialPartReader.readLinkedRefPart(buf, "passphrase")
                        return when (val presence = LinkedReference.presence(refId, "Credential has no passphrase part")) {
                            is LinkedReferencePresence.Present -> resolveLinkedSecretRef(presence.refId, visited)
                            is LinkedReferencePresence.Absent -> throw LocalSecretStore.SecretStoreTamperException(presence.message)
                        }
                    }
                    else -> throw envelope { CredentialPartReader.notFound(partName, "SshPrivateKey") }
                }
            }
            CredentialKinds.SECRET_FILE -> {
                buf.get().toInt() // partCount
                SecretHandle.secret(CredentialPartReader.readPositionalPart(buf, partName, "SecretFile", "originalName" to 0, "content" to 1))
            }
            CredentialKinds.CERTIFICATE -> {
                buf.get().toInt() // partCount
                when (partName) {
                    "keystore", "alias" ->
                        SecretHandle.secret(CredentialPartReader.readPositionalPart(buf, partName, "Certificate", "keystore" to 0, "alias" to 1))
                    "password" -> {
                        CredentialPartReader.skipPart(buf) // skip keystore part
                        CredentialPartReader.skipPart(buf) // skip alias part
                        val refId = CredentialPartReader.readLinkedRefPart(buf, "password")
                        return when (val presence = LinkedReference.presence(refId, "Credential has no password part")) {
                            is LinkedReferencePresence.Present -> resolveLinkedSecretRef(presence.refId, visited)
                            is LinkedReferencePresence.Absent -> throw LocalSecretStore.SecretStoreTamperException(presence.message)
                        }
                    }
                    else -> throw envelope { CredentialPartReader.notFound(partName, "Certificate") }
                }
            }
            CredentialKinds.ZIP -> SecretHandle.secret(envelope { CredentialPartReader.readZipPart(buf, partName) })
            CredentialKinds.USERNAME_COLON_PASSWORD -> {
                buf.get().toInt() // partCount
                when (partName) {
                    "username", "password" ->
                        SecretHandle.secret(CredentialPartReader.readPositionalPart(buf, partName, "UsernameColonPassword", "username" to 0, "password" to 1))
                    "value" -> {
                        // Read username part: readInlinePart returns the username value bytes
                        val usernameBytes = CredentialPartReader.readPartValue(buf)
                        // Read password length from header (pass name follows username value)
                        val passLen = CredentialPartReader.readPartHeader(buf)
                        // Read password value bytes (do NOT skip — we're at the value already)
                        val passwordBytes = ByteArray(passLen); buf.get(passwordBytes)
                        // Join with ASCII colon (0x3A)
                        SecretHandle.secret(usernameBytes + byteArrayOf(0x3A) + passwordBytes)
                    }
                    else -> throw envelope { CredentialPartReader.notFound(partName, "UsernameColonPassword") }
                }
            }
            else -> throw LocalSecretStore.SecretStoreTamperException("Unknown credential kind: $kindId")
        }
    }

    /**
     * Resolves a LinkedSecretRef by getting the SecretText part of the referenced credential.
     * Uses a visited set with depth cap ≤16 to detect circular linked secret references.
     * For SshPrivateKey/Certificate passphrase/password LinkedSecretRefs, this method
     * traverses through intermediate credentials following the ref chain until SecretText is found.
     *
     * Every hop walks the SAME view of the store, so the chain is resolved
     * against one consistent view and the passphrase is validated once, not
     * once per hop. The file is not read again: the view holds the bytes the
     * operation resolves against, so a file that disappears mid-operation
     * cannot make the operation see a different store half way through the
     * chain.
    */
    private fun resolveLinkedSecretRef(
        refId: CredentialsId,
        visited: MutableSet<CredentialsId> = mutableSetOf(),
        ): SecretHandle {
        // The hop's facts are already read: the reference, the kind of the
        // credential it names and the references already walked. What the
        // hop is, LinkedReference decides; this walk performs the effect
        // the decision names — it records the reference as walked, opens
        // the entry and reads or follows what the decision names.
        val refEntry = entries()[refId.value]
        return when (val decision = LinkedReference.decide(refId, refEntry?.kindId, visited)) {
            is LinkedReferenceDecision.Circular -> throw LocalSecretStore.SecretStoreTamperException(
                "Circular linked secret reference detected: " +
                    "${decision.chain.joinToString(" → ") { it.value }} → ${decision.refId.value}",
            )
            LinkedReferenceDecision.TooDeep -> throw LocalSecretStore.SecretStoreTamperException(
                "Linked secret reference chain exceeds maximum depth of ${LinkedReference.MAX_DEPTH}",
            )
            is LinkedReferenceDecision.NotFound ->
                throw LinkedSecretReferenceNotFoundException(decision.refId)
            is LinkedReferenceDecision.Mismatch -> throw LinkedSecretReferenceTypeMismatchException(
                decision.refId,
                "SecretText",
                decision.actualKindName,
            )
            LinkedReferenceDecision.TerminalValue,
            LinkedReferenceDecision.FollowSshPassphrase,
            LinkedReferenceDecision.FollowCertificatePassword -> {
                visited.add(refId)
                // A decision that proceeds is taken only for a credential
                // that exists, so the entry it names is there to open.
                val entry = requireNotNull(refEntry) { "Linked reference proceeded without an entry" }
                val hdr = header
                val dek = dek()

                // The AAD of the referenced entry comes from the format of the store
                // it lives in, so the seal that opens it is the one that format seals
                // with.
                val aad = format.aad(hdr, refId, entry.kindId)
                val plaintext = try {
                    AeadCipher.decrypt(dek, entry.sealed, aad)
                } catch (e: javax.crypto.AEADBadTagException) {
                    throw LocalSecretStore.SecretStoreTamperException(
                        "Tamper detected for referenced credential: ${refId.value}",
                        e,
                    )
                }

                when (decision) {
                    LinkedReferenceDecision.TerminalValue -> {
                        // Extract the "value" part from SecretText using canonical format
                        val buf = ByteBuffer.wrap(plaintext).order(ByteOrder.BIG_ENDIAN)
                        buf.get().toInt() // partCount
                        val nameLen = buf.get().toInt()
                        if (nameLen > buf.remaining()) {
                            throw LocalSecretStore.SecretStoreTamperException(
                                "Malformed envelope: nameLen($nameLen) exceeds remaining bytes(${buf.remaining()})",
                            )
                        }
                        buf.position(buf.position() + nameLen) // skip name "value"
                        val valueLen = buf.int
                        val valueBytes = ByteArray(valueLen); buf.get(valueBytes)
                        SecretHandle.secret(valueBytes)
                    }
                    LinkedReferenceDecision.FollowSshPassphrase ->
                        extractLinkedRefFromSshPrivateKey(plaintext, visited)
                    else -> extractLinkedRefFromCertificate(plaintext, visited)
                }
            }
        }
    }

    /**
     * Extracts the passphrase LinkedSecretRef from a SshPrivateKey and resolves it.
    */
    private fun extractLinkedRefFromSshPrivateKey(plaintext: ByteArray, visited: MutableSet<CredentialsId>): SecretHandle {
        val buf = ByteBuffer.wrap(plaintext).order(ByteOrder.BIG_ENDIAN)
        buf.get().toInt() // partCount
        // Skip username part
        run {
            val nameLen = buf.get().toInt() and 0xFF
            if (nameLen > buf.remaining()) {
                throw LocalSecretStore.SecretStoreTamperException(
                    "Malformed envelope: nameLen($nameLen) exceeds remaining bytes(${buf.remaining()})",
                )
            }
            buf.position(buf.position() + nameLen)
            val valueLen = buf.int; buf.position(buf.position() + valueLen)
        }
        // Skip privateKey part
        run {
            val nameLen = buf.get().toInt() and 0xFF
            if (nameLen > buf.remaining()) {
                throw LocalSecretStore.SecretStoreTamperException(
                    "Malformed envelope: nameLen($nameLen) exceeds remaining bytes(${buf.remaining()})",
                )
            }
            buf.position(buf.position() + nameLen)
            val valueLen = buf.int; buf.position(buf.position() + valueLen)
        }
        // Now at passphrase header: nameLen(1) + name + 4-byte marker
        val passphraseNameLen = buf.get().toInt() and 0xFF
        if (passphraseNameLen > buf.remaining()) {
            throw LocalSecretStore.SecretStoreTamperException("Malformed envelope: nameLen($passphraseNameLen) exceeds remaining bytes(${buf.remaining()})")
        }
        buf.position(buf.position() + passphraseNameLen)
        val marker = buf.int
        when (marker) {
            0xFFFFFFFF.toInt() -> {
                val refIdLen = buf.int
                val refIdBytes = ByteArray(refIdLen); buf.get(refIdBytes)
                val nextRefId = CredentialsId.from(String(refIdBytes, Charsets.UTF_8))
                return resolveLinkedSecretRef(nextRefId, visited)
            }
            0x00000000.toInt() -> {
                throw LocalSecretStore.SecretStoreTamperException("Credential has no passphrase part")
            }
            else -> throw LocalSecretStore.SecretStoreTamperException("SshPrivateKey passphrase must be linked-ref or absent")
        }
    }

    /**
     * Extracts the password LinkedSecretRef from a Certificate and resolves it.
    */
    private fun extractLinkedRefFromCertificate(plaintext: ByteArray, visited: MutableSet<CredentialsId>): SecretHandle {
        val buf = ByteBuffer.wrap(plaintext).order(ByteOrder.BIG_ENDIAN)
        buf.get().toInt() // partCount
        // Skip keystore part
        run {
            val nameLen = buf.get().toInt() and 0xFF
            if (nameLen > buf.remaining()) {
                throw LocalSecretStore.SecretStoreTamperException(
                    "Malformed envelope: nameLen($nameLen) exceeds remaining bytes(${buf.remaining()})",
                )
            }
            buf.position(buf.position() + nameLen)
            val valueLen = buf.int; buf.position(buf.position() + valueLen)
        }
        // Skip alias part
        run {
            val nameLen = buf.get().toInt() and 0xFF
            if (nameLen > buf.remaining()) {
                throw LocalSecretStore.SecretStoreTamperException(
                    "Malformed envelope: nameLen($nameLen) exceeds remaining bytes(${buf.remaining()})",
                )
            }
            buf.position(buf.position() + nameLen)
            val valueLen = buf.int; buf.position(buf.position() + valueLen)
        }
        // Now at password header: nameLen(1) + name + 4-byte marker
        val pwNameLen = buf.get().toInt() and 0xFF
        if (pwNameLen > buf.remaining()) {
            throw LocalSecretStore.SecretStoreTamperException("Malformed envelope: nameLen($pwNameLen) exceeds remaining bytes(${buf.remaining()})")
        }
        buf.position(buf.position() + pwNameLen)
        val marker = buf.int
        when (marker) {
            0xFFFFFFFF.toInt() -> {
                val pwRefIdLen = buf.int
                val pwRefIdBytes = ByteArray(pwRefIdLen); buf.get(pwRefIdBytes)
                val nextRefId = CredentialsId.from(String(pwRefIdBytes, Charsets.UTF_8))
                return resolveLinkedSecretRef(nextRefId, visited)
            }
            0x00000000.toInt() -> {
                throw LocalSecretStore.SecretStoreTamperException("Credential has no password part")
            }
            else -> throw LocalSecretStore.SecretStoreTamperException("Certificate password must be linked-ref or absent")
        }
    }
    }
