pipeline {
    stages {
        stage("envtest") {
            // The check has to live INSIDE this script block. The `export` is scoped to
            sh("""export MY_VAR=test_value && echo 'MY_VAR is set' && test "${'$'}MY_VAR" = test_value""", isScriptBlock = true, returnStdout = false)
        }
    }
}
