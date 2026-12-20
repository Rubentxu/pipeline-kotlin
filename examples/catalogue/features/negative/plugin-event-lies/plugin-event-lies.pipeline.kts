
// The subject is a plugin that declares an Event nobody contributes.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
