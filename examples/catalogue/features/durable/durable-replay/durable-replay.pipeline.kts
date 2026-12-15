// 32-durable-replay.pipeline.kts — the ONE real replay guarantee.
val home = System.getenv("PIPELINEK_E2E_HOME")
    ?: error("PIPELINEK_E2E_HOME is not set: this scenario must run under examples/run.sh")
val marker = "$home/effect.log"

pipeline {
    stages {
        stage("replay") {
            // The effect under trial. Its completion is journalled, so the
            sh("printf 'effect\\n' >> '$marker'")

            // The check, in the run that performs the effect. It says "exactly
            sh("test \"\$(wc -l < '$marker')\" -eq 1 && echo 'effects=1'")
        }
    }
}
