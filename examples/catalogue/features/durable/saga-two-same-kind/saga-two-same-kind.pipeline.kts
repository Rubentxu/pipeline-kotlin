//
import example.saga.SagaChainScript
import example.saga.sagaChain

val home = System.getenv("PIPELINEK_E2E_HOME") ?: System.getProperty("user.dir")

pipeline {
    stages {
        stage("Checkout") {
            sagaChain(
                sagaId = "checkout",
                actions = listOf(
                    SagaChainScript(
                        actionId = "reserve",
                        compensationId = "release",
                        resourceRef = "stock/42",
                        // The body writes ITS OWN ADDRESS to the log, so the trace says
                        forwardCommand = "echo \"\$PIPELINEK_SLOT\" >> '$home/effects.log'",
                        // The compensation of the FIRST action checks that the SECOND one
                        compensateCommand = "grep -q '^example.saga.charge.compensate$' '$home/effects.log' " +
                            "|| { echo 'SAGA-DID-NOT-COMPENSATE-IN-ORDER' >&2; exit 1; }; " +
                            "echo \"\$PIPELINEK_SLOT\" >> '$home/effects.log'",
                    ),
                    SagaChainScript(
                        actionId = "charge",
                        compensationId = "refund",
                        resourceRef = "payment/42",
                        forwardCommand = "echo \"\$PIPELINEK_SLOT\" >> '$home/effects.log'",
                        compensateCommand = "echo \"\$PIPELINEK_SLOT\" >> '$home/effects.log'",
                    ),
                    SagaChainScript(
                        actionId = "ship",
                        compensationId = "unship",
                        resourceRef = "parcel/42",
                        // The third action FAILS, and it fails BEFORE it does anything:
                        forwardCommand = "exit 1",
                        // Its compensation MUST NOT RUN — the forward left no effect, so
                        compensateCommand = "echo \"\$PIPELINEK_SLOT\" >> '$home/effects.log'",
                    ),
                ),
            )

            post {
                always {
                    sh(
                        "test \"$(cat '$home/effects.log')\" = " +
                            "\"$(printf 'example.saga.reserve.forward\\nexample.saga.charge.forward\\n" +
                            "example.saga.charge.compensate\\nexample.saga.reserve.compensate')\" " +
                            "|| { echo 'SAGA-DISPATCHED-A-BODY-BY-ITS-KIND' >&2; exit 1; }",
                    )
                }
            }

        }
    }
}
