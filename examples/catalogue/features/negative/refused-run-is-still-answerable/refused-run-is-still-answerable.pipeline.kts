// 35-refused-run-is-still-answerable.pipeline.kts — a run refused before it starts can still be asked about.
pipeline {
    stages {
        stage("Never runs") {
            sh("echo this stage must never run")
        }
    }
}
