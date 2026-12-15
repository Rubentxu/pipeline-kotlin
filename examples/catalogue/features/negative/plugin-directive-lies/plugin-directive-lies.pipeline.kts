
// The subject is a plugin that declares a Directive nobody contributes.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
