
// A Saga whose COMPENSATION happened, lost its answer, and was RECONCILED.
import example.saga.SagaChainScript
import example.saga.SagaProviderContract
import example.saga.sagaChain

val home = System.getenv("PIPELINEK_E2E_HOME") ?: System.getProperty("user.dir")

// Where the launcher wants this process's PID: the file lives beside the store, NOT in the
val pidFile = System.getenv("PIPELINEK_E2E_PID_FILE")
    ?: error("this scenario needs the launcher to say where to write its PID")
java.io.File(pidFile).writeText(ProcessHandle.current().pid().toString())

// The crash itself: kill the process that runs the pipeline, by the PID the script wrote.
val crash = "kill -9 \$(cat '$pidFile')"

pipeline {
    stages {
        stage("Checkout") {
            sagaChain(
                sagaId = "checkout",
                // The provider RECOGNISES ITS OWN KEYS, so the engine may ask it twice.
                providerContract = SagaProviderContract.ReconcilableByKey,
                actions = listOf(
                    SagaChainScript(
                        actionId = "reserve",
                        compensationId = "release",
                        resourceRef = "stock/42",
                        // The forward effect, keyed: the key is what lets the engine ask again
                        forwardCommand = "echo \"reserve:\$PIPELINEK_SAGA_OPERATION_KEY\" " +
                            ">> '$home/effects.log'",
                        // The compensation, keyed and IDEMPOTENT: asked about a key it has
                        compensateCommand = "if grep -q \"^release:\$PIPELINEK_SAGA_OPERATION_KEY\\\$\" " +
                            "'$home/effects.log'; then exit 0; fi; " +
                            "echo \"release:\$PIPELINEK_SAGA_OPERATION_KEY\" >> '$home/effects.log'; " +
                            crash,
                    ),
                    SagaChainScript(
                        actionId = "ship",
                        compensationId = "unship",
                        resourceRef = "parcel/42",
                        // The second action FAILS before it does anything: the provider's
                        forwardCommand = "exit 1",
                        compensateCommand = "echo \"unship:\$PIPELINEK_SAGA_OPERATION_KEY\" " +
                            ">> '$home/effects.log'",
                    ),
                ),
            )

            post {
                always {
                    // Exactly two lines: the forward effect and the ONE compensation that
                    sh(
                        "test \"\$(grep -c '^reserve:' '$home/effects.log')\" = 1 " +
                            "&& test \"\$(grep -c '^release:' '$home/effects.log')\" = 1 " +
                            "&& test \"\$(wc -l < '$home/effects.log')\" = 2 " +
                            "&& test -n \"\$(sed -n 's/^reserve://p' '$home/effects.log')\" " +
                            "&& test -n \"\$(sed -n 's/^release://p' '$home/effects.log')\" " +
                            "&& test \"\$(sed -n 's/^reserve://p' '$home/effects.log')\" " +
                            "!= \"\$(sed -n 's/^release://p' '$home/effects.log')\" " +
                            "|| { echo 'SAGA-REPEATED-OR-MISSED-THE-RECONCILIATION' >&2; exit 1; }",
                    )
                }
            }
        }
    }
}
