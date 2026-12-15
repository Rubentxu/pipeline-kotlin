// The subject is the WRITE step of the DSL, and its guarantee is that what
pipeline {
    stages {
        stage("write") {
            writeFile(file = "out/canary-writefile.txt", text = "CANARY-WRITEFILE")
        }
        stage("read-back") {
            sh("grep -qx CANARY-WRITEFILE out/canary-writefile.txt")
        }
    }
}
