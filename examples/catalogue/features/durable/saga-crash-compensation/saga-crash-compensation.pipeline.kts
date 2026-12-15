
// A Saga whose COMPENSATION happened and whose answer was LOST.
import example.saga.SagaChainScript
import example.saga.sagaChain

val home = System.getenv("PIPELINEK_E2E_HOME") ?: System.getProperty("user.dir")

// Where the launcher wants this process's PID. The launcher is the only one
val pidFile = System.getenv("PIPELINEK_E2E_PID_FILE")
    ?: error("this scenario needs the launcher to say where to write its PID")
java.io.File(pidFile).writeText(ProcessHandle.current().pid().toString())

// The death itself: kill the process that runs the pipeline, by the PID the
val crash = "kill -9 \$(cat '$pidFile')"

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
                        forwardCommand = "echo reserve >> '$home/effects.log'",
                        // Never reached: the walk stops at the obligation that
                        compensateCommand = "echo release >> '$home/effects.log'",
                    ),
                    SagaChainScript(
                        actionId = "charge",
                        compensationId = "refund",
                        resourceRef = "payment/42",
                        forwardCommand = "echo charge >> '$home/effects.log'",
                        // The compensation lands in the world, and the process
                        compensateCommand = "echo refund >> '$home/effects.log'; " + crash,
                    ),
                    SagaChainScript(
                        actionId = "ship",
                        compensationId = "unship",
                        resourceRef = "parcel/42",
                        // The third action FAILS before it does anything: the
                        forwardCommand = "exit 1",
                        compensateCommand = "echo unship >> '$home/effects.log'",
                    ),
                ),
            )

            post {
                always {
                    // Three lines: the two forward effects and the ONE refund
                    sh(
                        "test \"$(cat '$home/effects.log')\" = " +
                            "\"$(printf 'reserve\\ncharge\\nrefund')\" " +
                            "|| { echo 'SAGA-REPEATED-OR-TOUCHED-A-FOREIGN-RESOURCE' >&2; exit 1; }",
                    )
                }
            }
        }
    }
}
