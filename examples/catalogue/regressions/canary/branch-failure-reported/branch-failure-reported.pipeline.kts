// The subject is what a FAILED branch leaves behind: the side effect it
pipeline {
    stages {
        stage("branches") {
            parallel {
                branch("left") {
                    sh("mkdir -p /workspace/out && printf 'left\\n' > /workspace/out/canary-branch-left.txt")
                }
                branch("right") {
                    sh("mkdir -p /workspace/out && printf 'right\\n' > /workspace/out/canary-branch-right.txt && exit 3")
                }
            }
        }
    }
}
