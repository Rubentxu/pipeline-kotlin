// The subject is the seven binding kinds, and the launcher seeds each of them

// Shell variable expansion inside a string. The correct Kotlin escape is

// The door is asked through the product's own entry point, which the launcher
val product = System.getenv("PIPELINEK_E2E_PRODUCT")
    ?: error("PIPELINEK_E2E_PRODUCT is not set: this scenario must run under examples/run.sh")

pipeline {
    stages {
        stage("credentials-bindings") {
            withCredentials(listOf(
                // STRING
                StepSpec.CredentialsBinding.string(
                    "string-creds",
                    "API_KEY"
                ),
                // USERNAME_PASSWORD
                StepSpec.CredentialsBinding.usernamePassword(
                    "userpass-creds",
                    "DB_USER",
                    "DB_PASS"
                ),
                // SSH_USER_PRIVATE_KEY
                StepSpec.CredentialsBinding.sshUserPrivateKey(
                    "ssh-creds",
                    "SSH_KEY_FILE"
                ),
                // FILE
                StepSpec.CredentialsBinding.file(
                    "file-creds",
                    "SECRET_FILE"
                ),
                // CERTIFICATE
                StepSpec.CredentialsBinding.certificate(
                    "cert-creds",
                    "KEYSTORE_PATH"
                ),
                // ZIP
                StepSpec.CredentialsBinding.zip(
                    "zip-creds",
                    "ZIP_PATH"
                ),
                // USERNAME_COLON_PASSWORD
                StepSpec.CredentialsBinding.usernameColonPassword(
                    "ucp-creds",
                    "U_P"
                )
            )) {
                sh("echo API_KEY=\${API_KEY} DB_USER=\${DB_USER} SSH_KEY_FILE=\${SSH_KEY_FILE} SECRET_FILE=\${SECRET_FILE} KEYSTORE_PATH=\${KEYSTORE_PATH} ZIP_PATH=\${ZIP_PATH} U_P=\${U_P}")
                // The first version of this line echoed "resolved successfully"
                sh("test -n \"\${API_KEY}\" && test -n \"\${DB_USER}\" && test -n \"\${SSH_KEY_FILE}\" && test -n \"\${SECRET_FILE}\" && test -n \"\${KEYSTORE_PATH}\" && test -n \"\${ZIP_PATH}\" && test -n \"\${U_P}\"")
                echo("7 credential binding kinds resolved")
            }
        }

        stage("credentials-door") {
            // The door, from the outside. These are the product's own verbs,
            sh(
                """
                mkdir -p empty-store
                fresh="${'$'}PWD/empty-store/creds.bin"

                # 1. There is no store here at all. The operator has no
                #    passphrase, and the honest answer is "there is nothing
                #    stored" -- not a request for a key to a door that does
                #    not exist.
                out=$(env -u PIPELINE_STORE_PASSPHRASE PIPELINE_CREDENTIALS_STORE="${'$'}fresh" '${product}' credentials list 2>&1); code=${'$'}?
                if [ "${'$'}code" = "0" ]; then
                    echo NO_STORE_NEEDS_NO_KEY
                else
                    echo "listing an absent store answered ${'$'}code instead of 0:" >&2
                    echo "${'$'}out" >&2
                    echo LEG_no_store_needs_no_key
                fi

                # 2. And looking must not leave a store behind. A verb that
                #    only reads has nothing to create.
                if [ ! -e "${'$'}fresh" ]; then
                    echo NO_STORE_LEAVES_NO_FILE
                else
                    echo "listing an absent store created it" >&2
                    echo LEG_no_store_leaves_no_file
                fi

                # 3. The store IS here and no passphrase comes with it. The
                #    code it answers with is the one the taxonomy declares for
                #    a store that cannot be OPENED, and it is the SAME code a
                #    wrong passphrase gets: what tells the two apart is the
                #    SENTENCE, not the number. A program that branches on the
                #    code cannot tell them apart, and one that reads the
                #    refusal can, so the refusal is what this checks.
                out=$(env -u PIPELINE_STORE_PASSPHRASE '${product}' credentials list 2>&1); code=${'$'}?
                if [ "${'$'}code" = "3" ] && echo "${'$'}out" | grep -q 'Passphrase required'; then
                    echo NO_PASSPHRASE_IS_ITS_OWN_ANSWER
                else
                    echo "a store with no passphrase answered ${'$'}code instead of 3:" >&2
                    echo "${'$'}out" >&2
                    echo LEG_no_passphrase_is_its_own_answer
                fi

                # 4. The passphrase is wrong. The store must come out of it
                #    exactly as it went in: same bytes, credential alive.
                #    A passphrase that does not match is not allowed to
                #    change anything, and saying "removed" while it does is
                #    the worst kind of answer there is.
                before=$(cksum < "${'$'}PIPELINE_CREDENTIALS_STORE")
                out=$(PIPELINE_STORE_PASSPHRASE=wrong-key '${product}' credentials remove string-creds 2>&1); code=${'$'}?
                after=$(cksum < "${'$'}PIPELINE_CREDENTIALS_STORE")
                if [ "${'$'}code" = "3" ] && [ "${'$'}before" = "${'$'}after" ]; then
                    echo WRONG_KEY_CHANGES_NOTHING
                else
                    echo "removing with a wrong passphrase answered ${'$'}code and left the store ${'$'}before -> ${'$'}after:" >&2
                    echo "${'$'}out" >&2
                    echo LEG_wrong_key_changes_nothing
                fi

                # 5. And it says WHICH answer it is. "Passphrase required"
                #    would send the operator looking for a variable they
                #    already set.
                out=$(PIPELINE_STORE_PASSPHRASE=wrong-key '${product}' credentials list 2>&1); code=${'$'}?
                if [ "${'$'}code" = "3" ] && echo "${'$'}out" | grep -q 'does not match'; then
                    echo WRONG_KEY_IS_NAMED
                else
                    echo "a wrong passphrase answered ${'$'}code and said:" >&2
                    echo "${'$'}out" >&2
                    echo LEG_wrong_key_is_named
                fi

                # 6. Removing what was never there says so, instead of
                #    reporting a removal that did not happen.
                #
                #    The door is asked with an EXPLICIT key over a store this
                #    scenario owns. The controller's own key does not travel
                #    into a step any more -- a step inherits the environment
                #    minus the controller's credential material -- so a case
                #    that needs the door open asks for the key it needs
                #    instead of borrowing one it no longer inherits. What is
                #    under test is the ANSWER ("there is no credential by that
                #    name"), not where the key came from.
                mkdir -p own-store
                own="${'$'}PWD/own-store/creds.bin"
                printf 'own-fixture-secret' \
                    | PIPELINE_CREDENTIALS_STORE="${'$'}own" PIPELINE_STORE_PASSPHRASE=own-fixture-key \
                        '${product}' credentials add --kind secret-text --from-stdin own-credential >/dev/null 2>&1
                out=$(PIPELINE_CREDENTIALS_STORE="${'$'}own" PIPELINE_STORE_PASSPHRASE=own-fixture-key '${product}' credentials remove no-such-credential 2>&1); code=${'$'}?
                if [ "${'$'}code" = "2" ] && echo "${'$'}out" | grep -q 'No credential named'; then
                    echo MISSING_CREDENTIAL_IS_NAMED
                else
                    echo "removing an absent credential answered ${'$'}code and said:" >&2
                    echo "${'$'}out" >&2
                    echo LEG_missing_credential_is_named
                fi
                """.trimIndent(),
            )
        }
    }
}
