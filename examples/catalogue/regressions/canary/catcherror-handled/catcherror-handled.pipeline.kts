// The subject is a CAUGHT failure: the run continues, and the run's
pipeline {
    stages {
        stage("handled") {
            catchError {
                sh("exit 1")
            }
            sh("mkdir -p /workspace/out && printf 'caught\\n' > /workspace/out/canary-caught.txt")
        }
    }
}
