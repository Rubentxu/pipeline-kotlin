
// The subject is a plugin artifact the runtime cannot read.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
