
// The SAME chain as the scenario before it, with ONE thing changed: the provider cannot
import example.saga.SagaChainScript
import example.saga.SagaProviderContract
import example.saga.sagaChain

val home = System.getenv("PIPELINEK_E2E_HOME") ?: System.getProperty("user.dir")

pipeline {
    stages {
        stage("Checkout") {
            sagaChain(
                sagaId = "checkout",
                // THE ONE DIFFERENCE. The provider cannot promise that a failed call left
                providerContract = SagaProviderContract.FailureMayHaveApplied,
                actions = listOf(
                    SagaChainScript(
                        actionId = "reserve",
                        compensationId = "release",
                        resourceRef = "stock/42",
                        forwardCommand = "echo reserve >> '$home/effects.log'",
                        compensateCommand = "echo release >> '$home/effects.log'",
                    ),
                    SagaChainScript(
                        actionId = "charge",
                        compensationId = "refund",
                        resourceRef = "payment/42",
                        forwardCommand = "echo charge >> '$home/effects.log'",
                        compensateCommand = "echo refund >> '$home/effects.log'",
                    ),
                    SagaChainScript(
                        actionId = "ship",
                        compensationId = "unship",
                        resourceRef = "parcel/42",
                        // The third action FAILS, and this time the provider CANNOT say
                        forwardCommand = "exit 1",
                        compensateCommand = "echo unship >> '$home/effects.log'",
                    ),
                ),
            )

            post {
                always {
                    // The two forwards happened, and NOTHING was compensated. Not the third
                    sh(
                        "test \"$(cat '$home/effects.log')\" = \"$(printf 'reserve\\ncharge')\" " +
                            "|| { echo 'SAGA-COMPENSATED-WHILE-IN-DOUBT' >&2; exit 1; }",
                    )
                }
            }

        }
    }
}
