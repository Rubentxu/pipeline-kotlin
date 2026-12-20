// dir() subdirectory semantics + effective cwd coherence.
pipeline {
    stages {
        stage("dir-contract") {
            dir("nested/deep") {
                sh("mkdir -p out && pwd > out/pwd.txt")
            }
        }
    }
}
