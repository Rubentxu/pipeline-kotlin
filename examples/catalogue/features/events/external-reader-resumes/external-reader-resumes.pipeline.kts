
// THE GUARANTEE UNDER TRIAL

pipeline {
    stages {
        stage("parallel-branches") {
            parallel {
                branch("a") { echo("a") }
                branch("b") { echo("b") }
                branch("c") { echo("c") }
            }
        }
    }
}
