// The subject is a SAGA that settles: the engine ran the actions of the
import example.saga.SagaChainScript
import example.saga.sagaChain

val log = "/workspace/out/canary-saga-effects.log"

pipeline {
    stages {
        stage("checkout") {
            sagaChain(
                sagaId = "canary-checkout",
                actions = listOf(
                    SagaChainScript(
                        actionId = "reserve",
                        compensationId = "release",
                        resourceRef = "stock/42",
                        forwardCommand = "mkdir -p /workspace/out && echo reserve >> '$log'",
                        compensateCommand = "echo release >> '$log'",
                    ),
                    SagaChainScript(
                        actionId = "charge",
                        compensationId = "refund",
                        resourceRef = "payment/42",
                        forwardCommand = "echo charge >> '$log'",
                        compensateCommand = "echo refund >> '$log'",
                    ),
                ),
            )
            sh("test \"$(wc -l < '$log')\" -eq 2")
        }
    }
}
