// A directive key that no contributor registers must fail CLOSED and name the

pipeline {
    stages {
        stage("Unknown directive") {
            directives {
                directive("acme.no.such.directive", """{}""")
            }
            sh("echo should never run")
        }
    }
}
