
// The capability under trial is the REPEAT COUNT, and a count needs no store:
import example.block.repeatBlock
pipeline {
    stages {
        stage("Repeat") {
            // The repeat COUNT is this scenario's whole subject: `repeatBlock(2)`
            repeatBlock(2) {
                // The body prints its marker AND appends it, so the run's output shows the body
                sh("echo iteration | tee -a iterations.txt")
            }
            sh("test \"$(wc -l < iterations.txt)\" -eq 2")
        }
    }
}
