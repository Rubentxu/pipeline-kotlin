// An EXTERNAL directive plugin, discovered through ServiceLoader and admitted

pipeline {
    stages {
        stage("Acquire lock") {
            directives {
                directive("acme.lock", """{"resource":"prod"}""")
            }
            sh("echo acquired")
        }
    }
}
