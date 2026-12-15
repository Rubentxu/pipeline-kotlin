// The subject is a COUNT: the body of a repeated block runs exactly as
import example.block.repeatBlock

pipeline {
    stages {
        stage("repeat") {
            repeatBlock(2) {
                sh("echo iteration | tee -a iterations.txt")
            }
            sh("test \"$(wc -l < iterations.txt)\" -eq 2")
            sh("mkdir -p /workspace/out && cp iterations.txt /workspace/out/canary-iterations.txt")
        }
    }
}
