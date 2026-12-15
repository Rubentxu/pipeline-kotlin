
// THE GUARANTEE UNDER TRIAL

pipeline {
    stages {
        stage("first") {
            sh("echo 'this one works'")
        }
        stage("second") {
            sh("exit 4")
        }
    }
}
