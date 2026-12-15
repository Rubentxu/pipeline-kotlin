
// The subject is a plugin that claims to need something its own code never asks for.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
