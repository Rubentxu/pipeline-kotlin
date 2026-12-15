// Regresion de no-filtracion de secretos en logs de pipeline-kotlin.
pipeline {
    stages {
        stage("clean-build") {
            sh("echo 'compiling rust-canary v0.1.0'")
            sh("echo 'all 2 tests passed'")
            sh("ls -la /workspace | head -3")
        }
    }
}
