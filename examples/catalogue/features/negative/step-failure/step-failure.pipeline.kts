// A command that fails must fail the whole run, and the report must say WHICH
pipeline {
    stages {
        stage("failing-command") {
            sh("echo 'the command refuses to succeed' && exit 1")
        }
    }
}
