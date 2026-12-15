// The subject is the READ side of the file steps: `readFile` and
pipeline {
    stages {
        stage("roundtrip") {
            sh("mkdir -p out && printf 'CANARY-READFILE\\n' > out/canary-readfile.txt")
            readFile("out/canary-readfile.txt")
            fileExists("out/canary-readfile.txt")
            fileExists("out/canary-absent.txt")
            sh("grep -qx CANARY-READFILE out/canary-readfile.txt && test ! -e out/canary-absent.txt")
        }
    }
}
