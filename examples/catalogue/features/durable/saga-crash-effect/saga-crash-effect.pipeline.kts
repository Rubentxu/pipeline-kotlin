
// A Saga whose forward effect HAPPENED and whose answer was LOST.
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
                        // The effect lands in the world, and the process dies
                        forwardCommand = "echo reserve >> '$home/effects.log'; " + crash,
                        // Never reached: the resumed run does not compensate on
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
                        forwardCommand = "echo ship >> '$home/effects.log'",
                        compensateCommand = "echo unship >> '$home/effects.log'",
                    ),
                ),
            )

            post {
                always {
                    // Exactly ONE line: the first action's effect, once. A
                    sh(
                        "test \"$(cat '$home/effects.log')\" = \"reserve\" " +
                            "|| { echo 'SAGA-REPEATED-OR-MADE-UP-ITS-MIND' >&2; exit 1; }",
                    )
                }
            }
        }
    }
}
