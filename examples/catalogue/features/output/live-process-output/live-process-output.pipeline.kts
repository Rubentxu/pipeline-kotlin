
// The output of a PROCESS has to reach the terminal, not only the output of
pipeline {
    stages {
        stage("live") {
            sh("echo RAW_PROCESS_MARKER", isScriptBlock = false, returnStdout = false)
            sh("echo STDERR_ONLY_MARKER >&2", isScriptBlock = false, returnStdout = false)
        }
    }
}
