
// The subject is the swap: the operator approved some bytes, and the bytes on disk are not them.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
