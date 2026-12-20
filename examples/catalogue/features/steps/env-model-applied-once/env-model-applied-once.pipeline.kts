pipeline {
    stages {
        stage("env") {
            // The environment model is applied ONCE per journey.
            withEnv(mapOf("JAVA_HOME" to "/opt/jdk", "PATH" to "/usr/bin:/bin")) {
                sh(
                    """test "${'$'}PATH" = "/opt/jdk/bin:/usr/bin:/bin" || { printf 'OBSERVED_PATH=%s\n' "${'$'}PATH"; exit 1; }""",
                )
            }
        }
    }
}
