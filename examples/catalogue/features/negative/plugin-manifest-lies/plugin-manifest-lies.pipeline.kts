
// The subject is a plugin that ADMITS and then lies.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
