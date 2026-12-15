
// The capability under trial is the WRITE, and a write needs no store: what
pipeline {
    stages {
        stage("writefile-step") {
            writeFile(file = "out.txt", text = "hello")
            // `cat` prints whatever is there and exits 0 whether the file
            sh("grep -qx hello out.txt")
        }
    }
}
