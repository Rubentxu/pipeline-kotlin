
// THE GUARANTEE UNDER TRIAL
pipeline {
    stages {
        stage("workspace-control") {
            // A relative path, resolved inside this example's own private workspace. It used to
            dir("workflow-test") {
                sh("echo 'inside dir'")
                // `dir` exists to move the working directory, and "it ran" is
                sh("pwd > where.txt && test -s where.txt && grep -q 'workflow-test' where.txt")
                sh("touch marker")
            }
            deleteDir()
            // `deleteDir` is a destructive step, and its guarantee is an
            sh("test ! -e workflow-test/marker && test ! -e workflow-test/where.txt")
        }
        stage("retry-block") {
            timeout(30, "SECONDS") {
                retry(3) {
                    sh("echo 'step-A'")
                    sh("echo 'step-B'")
                }
            }
        }
        stage("error-handling") {
            catchError {
                sh("exit 1")
            }
        }
    }
}
