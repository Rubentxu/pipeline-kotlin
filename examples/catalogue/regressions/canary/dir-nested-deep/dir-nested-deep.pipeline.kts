// The subject is the DEPTH of the working-directory contract: five levels
pipeline {
    stages {
        stage("nested") {
            dir("a/b/c/d/e") {
                sh("printf 'CANARY-DEEP\\n' > payload.txt")
            }
            dir("a/b/c/d/e") {
                sh("cat payload.txt | grep -qx CANARY-DEEP")
            }
            sh("pwd | grep -qx /workspace && mkdir -p /workspace/out && printf 'restored\\n' > /workspace/out/canary-dir-restore.txt")
        }
    }
}
