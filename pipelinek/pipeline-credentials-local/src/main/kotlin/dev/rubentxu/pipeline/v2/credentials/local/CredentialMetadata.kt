package dev.rubentxu.pipeline.v2.credentials.local

/**
 * What the store says about one credential WITHOUT opening it.
 *
 * This is the metadata-only projection of a stored credential: the fields a
 * consumer needs to know WHAT is there, and nothing else. It deliberately
 * has no field that could carry a value: no secret bytes, no password, no
 * part of any kind, and not even a length or a prefix a value could be
 * recognised from. A projection built from this type cannot leak a secret
 * by serialising what it holds, because what it holds never was one.
 *
 * The kind is the name the credential gives itself — the same name the text
 * listing prints. The scope is the scope every stored credential reads back
 * with: the store's canonical form does not persist a scope of its own, so
 * an entry carries the global scope, exactly as the typed credential the
 * store hands back does. The state is `present` for every entry the store
 * lists: an entry that is in the inventory is there, and this projection
 * does not open it to ask anything more.
 *
 * @property id the credential identifier. An identifier is a public
 *   reference, not secret material.
 * @property kind the kind of credential, named as the credential names it.
 * @property scope where the credential can be used.
 * @property state whether the credential is there: `present` while the
 *   store lists it.
 */
internal data class CredentialMetadata(
    val id: String,
    val kind: String,
    val scope: String,
    val state: String,
)
