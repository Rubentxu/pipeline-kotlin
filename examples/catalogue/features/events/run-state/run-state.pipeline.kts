// 07-run-state.pipeline.kts — what the product says about a run that is over.
pipeline {
    stages {
        stage("work") {
            sh("echo 'the-step-that-finished'")
        }
    }
}
