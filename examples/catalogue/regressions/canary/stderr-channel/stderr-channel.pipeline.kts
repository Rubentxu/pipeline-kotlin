// The subject is the OTHER channel: the engine's own launch event has to
pipeline {
    stages {
        stage("launch") {
            sh("printf 'CANARY-STEP-TEXT\\n'")
        }
    }
}
