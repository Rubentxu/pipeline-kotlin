
// The subject is a composition where two DIFFERENT artifacts claim the same plugin identity, and
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
