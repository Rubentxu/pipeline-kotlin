
// The subject is a plugin whose manifest forgets to declare a capability its own code demands.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
