package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.CredentialsId

/**
 * The owner of the construction of a [StepSpec.CredentialsBinding] from its
 * kind and its already-read fields.
 *
 * The flat binding carries every variable field any shape may use, most of
 * them empty for a given kind, so the kind alone decides which fields the
 * shape requires: `STRING`, `FILE`, `ZIP` and `USERNAME_COLON_PASSWORD`
 * require the variable; `USERNAME_PASSWORD` requires the username and the
 * password variables; `SSH_USER_PRIVATE_KEY` requires the key file variable
 * and leaves the passphrase and username variables optional; `CERTIFICATE`
 * requires the keystore variable and leaves the alias and password variables
 * optional. A field the shape does not require is carried as supplied, so a
 * binding built here is the binding the flat shape always described.
 *
 * The named factories are the valid cases of [create]: each one spells the
 * fields its shape requires as ordinary arguments, so a caller cannot ask
 * for a shape without naming what it occupies. The public companion of the
 * binding delegates to these factories, and this object holds the one
 * construction path the two spellings share.
 *
 * A refusal names the kind and the missing field, and never echoes a
 * supplied value: the credential identifier and the variable names a caller
 * passed stay out of the error, so a binding failure cannot carry them into
 * a log.
 */
internal object BindingFactory {

    /**
     * Builds the binding of [kind] for [credentialsId] from its fields.
     *
     * Throws [IllegalArgumentException] naming the kind and the first missing
     * required field when a field the kind requires is absent. Optional
     * fields and fields the kind does not use are carried as supplied.
     */
    fun create(
        kind: StepSpec.CredentialsBinding.Kind,
        credentialsId: CredentialsId,
        variable: String? = null,
        usernameVariable: String? = null,
        passwordVariable: String? = null,
        keyFileVariable: String? = null,
        passphraseVariable: String? = null,
        keystoreVariable: String? = null,
        aliasVariable: String? = null,
    ): StepSpec.CredentialsBinding {
        when (kind) {
            StepSpec.CredentialsBinding.Kind.STRING ->
                variable ?: throw IllegalArgumentException("STRING binding requires a variable name")
            StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD -> {
                usernameVariable
                    ?: throw IllegalArgumentException("USERNAME_PASSWORD binding requires usernameVariable")
                passwordVariable
                    ?: throw IllegalArgumentException("USERNAME_PASSWORD binding requires passwordVariable")
            }
            StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY ->
                keyFileVariable
                    ?: throw IllegalArgumentException("SSH_USER_PRIVATE_KEY binding requires keyFileVariable")
            StepSpec.CredentialsBinding.Kind.FILE ->
                variable ?: throw IllegalArgumentException("FILE binding requires a variable name")
            StepSpec.CredentialsBinding.Kind.CERTIFICATE ->
                keystoreVariable
                    ?: throw IllegalArgumentException("CERTIFICATE binding requires keystoreVariable")
            StepSpec.CredentialsBinding.Kind.ZIP ->
                variable ?: throw IllegalArgumentException("ZIP binding requires a variable name")
            StepSpec.CredentialsBinding.Kind.USERNAME_COLON_PASSWORD ->
                variable ?: throw IllegalArgumentException("USERNAME_COLON_PASSWORD binding requires a variable name")
        }
        return StepSpec.CredentialsBinding(
            kind = kind,
            credentialsId = credentialsId,
            variable = variable,
            usernameVariable = usernameVariable,
            passwordVariable = passwordVariable,
            keyFileVariable = keyFileVariable,
            passphraseVariable = passphraseVariable,
            keystoreVariable = keystoreVariable,
            aliasVariable = aliasVariable,
        )
    }

    /** Builds a `STRING` binding: one opaque text value in [variable]. */
    fun string(credentialsId: String, variable: String): StepSpec.CredentialsBinding =
        create(StepSpec.CredentialsBinding.Kind.STRING, CredentialsId(credentialsId), variable = variable)

    /** Builds a `USERNAME_PASSWORD` binding in its two variables. */
    fun usernamePassword(
        credentialsId: String,
        usernameVariable: String,
        passwordVariable: String,
    ): StepSpec.CredentialsBinding = create(
        StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD,
        CredentialsId(credentialsId),
        usernameVariable = usernameVariable,
        passwordVariable = passwordVariable,
    )

    /** Builds an `SSH_USER_PRIVATE_KEY` binding, with its optional variables. */
    fun sshUserPrivateKey(
        credentialsId: String,
        keyFileVariable: String,
        passphraseVariable: String? = null,
        usernameVariable: String? = null,
    ): StepSpec.CredentialsBinding = create(
        StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY,
        CredentialsId(credentialsId),
        keyFileVariable = keyFileVariable,
        passphraseVariable = passphraseVariable,
        usernameVariable = usernameVariable,
    )

    /** Builds a `FILE` binding: the credential file published in [variable]. */
    fun file(credentialsId: String, variable: String): StepSpec.CredentialsBinding =
        create(StepSpec.CredentialsBinding.Kind.FILE, CredentialsId(credentialsId), variable = variable)

    /** Builds a `CERTIFICATE` binding, with its optional alias and password variables. */
    fun certificate(
        credentialsId: String,
        keystoreVariable: String,
        aliasVariable: String? = null,
        passwordVariable: String? = null,
    ): StepSpec.CredentialsBinding = create(
        StepSpec.CredentialsBinding.Kind.CERTIFICATE,
        CredentialsId(credentialsId),
        keystoreVariable = keystoreVariable,
        aliasVariable = aliasVariable,
        passwordVariable = passwordVariable,
    )

    /** Builds a `ZIP` binding: the archive published in [variable]. */
    fun zip(credentialsId: String, variable: String): StepSpec.CredentialsBinding =
        create(StepSpec.CredentialsBinding.Kind.ZIP, CredentialsId(credentialsId), variable = variable)

    /** Builds a `ZIP` binding that also names a password variable. */
    fun zip(credentialsId: String, variable: String, passwordVariable: String): StepSpec.CredentialsBinding =
        create(
            StepSpec.CredentialsBinding.Kind.ZIP,
            CredentialsId(credentialsId),
            variable = variable,
            passwordVariable = passwordVariable,
        )

    /** Builds a `USERNAME_COLON_PASSWORD` binding: the pair published in [variable]. */
    fun usernameColonPassword(credentialsId: String, variable: String): StepSpec.CredentialsBinding = create(
        StepSpec.CredentialsBinding.Kind.USERNAME_COLON_PASSWORD,
        CredentialsId(credentialsId),
        variable = variable,
    )
}
