pipeline {
    stages {
        stage("build") {
            withEnv(listOf("KEY=value", "BUILD_VERSION=1.0.0")) {
                echo("building...")
                // Inside the block on purpose: `withEnv` scopes the variables to
                sh("""test "${'$'}KEY" = value && test "${'$'}BUILD_VERSION" = 1.0.0""")
            }
        }
    }
}
