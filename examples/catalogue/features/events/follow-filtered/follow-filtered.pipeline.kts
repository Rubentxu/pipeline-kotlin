
// THE GUARANTEE UNDER TRIAL

pipeline {
    stages {
        stage("first") {
            sh("echo 'the step that ends the run'")
        }
    }
}
