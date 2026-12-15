
// THE GUARANTEE UNDER TRIAL

pipeline {
    stages {
        stage("verdict") {
            sh("echo 'this one works'")
            sh("echo 'this one refuses' && exit 3")
        }
    }
}
