
// Two scripted control flows in one scenario: a branch that takes one arm, and
pipeline {
    stages {
        stage("scripted-control-flow") {
            script {
                val x = 1
                if (x > 0) {
                    sh("echo 'x is positive'")
                } else {
                    sh("echo 'x is not positive'")
                }
            }
            sh("""for i in 1 2 3; do echo "iteration ${'$'}i"; done > iterations.txt""", isScriptBlock = true, returnStdout = false)
            sh("""test "${'$'}(wc -l < iterations.txt)" -eq 3""")
        }
    }
}
