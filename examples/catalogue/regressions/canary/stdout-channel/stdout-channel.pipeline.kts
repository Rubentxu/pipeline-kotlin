// The subject is the CHANNEL: what a step prints has to reach the run's
pipeline {
    stages {
        stage("stdout") {
            sh("printf 'CANARY-STDOUT-MARKER\\n'")
        }
    }
}
