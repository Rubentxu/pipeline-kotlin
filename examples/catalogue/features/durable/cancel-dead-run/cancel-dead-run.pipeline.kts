// 39-cancel-dead-run.pipeline.kts — closing a run whose writer was killed.
val pidFile = System.getenv("PIPELINEK_E2E_PID_FILE")
    ?: error("PIPELINEK_E2E_PID_FILE is not set: this scenario must run under examples/run.sh")

// The writer's own pid, so the stage below can kill the writer. The file
java.io.File(pidFile).writeText(ProcessHandle.current().pid().toString())

pipeline {
    stages {
        stage("work") {
            // A step that finishes. Its row reaches a terminal state.
            sh("echo 'the-step-that-finished'")

            // The writer dies here. The step below never runs, its journal row
            sh("kill -9 \$(cat '$pidFile')")
            sh("echo 'never-reached'")
        }
    }
}
