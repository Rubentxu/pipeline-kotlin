// The subject is the boundary between the controller's authority and the

// Shell variable expansion inside a string. The correct Kotlin escape is

// The controller's own passphrase. It is READ, never printed, and never written
val controllerPassphrase = System.getenv("PIPELINE_STORE_PASSPHRASE")
    ?: error(
        "PIPELINE_STORE_PASSPHRASE is not set: this scenario needs a controller that has a store",
    )

pipeline {
    stages {
        // 1. The precondition. The store is opened only when the run binds a
        stage("the-store-opened") {
            withCredentials(listOf(
                StepSpec.CredentialsBinding.string(
                    "store-witness",
                    "WITNESS"
                ),
            )) {
                sh("test -n \"\${WITNESS}\" && echo THE_STORE_OPENED_FOR_THE_BINDING")
            }
        }

        // 2. The child's environment, as the shell sees it. The passphrase the
        stage("the-inherited-env") {
            sh(
                """
                out=$(sh -c env)
                if printf '%s\n' "${'$'}out" | grep -q '^PIPELINE_STORE_PASSPHRASE='; then
                    echo PASSPHRASE_LEAKED_INTO_THE_CHILD_ENV
                else
                    echo PASSPHRASE_NOT_IN_THE_CHILD_ENV
                fi

                # The locator is not the credential. It says WHERE the store is,
                # and without the passphrase it says nothing anybody can use, so
                # it crosses.
                if printf '%s\n' "${'$'}out" | grep -q '^PIPELINE_CREDENTIALS_STORE='; then
                    echo THE_STORE_LOCATOR_REACHED_THE_CHILD
                else
                    echo THE_STORE_LOCATOR_DID_NOT_REACH_THE_CHILD
                fi
                """.trimIndent(),
            )
        }

        // 3. The request channel. What the pipeline declares on purpose is
        stage("the-declared-env") {
            environment {
                env("PIPELINE_STORE_PASSPHRASE", controllerPassphrase)
            }
            sh(
                """
                if [ -n "${'$'}PIPELINE_STORE_PASSPHRASE" ]; then
                    echo THE_DECLARED_PASSPHRASE_REACHED_THE_CHILD
                else
                    echo THE_DECLARED_PASSPHRASE_DID_NOT_REACH_THE_CHILD
                fi
                """.trimIndent(),
            )
        }

        // 4. And a credential that reaches an output is MASKED there. The
        stage("the-redaction") {
            environment {
                env("PIPELINE_STORE_PASSPHRASE", controllerPassphrase)
            }
            sh("echo \"THE_DECLARED_PASSPHRASE_VALUE=\${PIPELINE_STORE_PASSPHRASE}\"")
        }
    }
}
