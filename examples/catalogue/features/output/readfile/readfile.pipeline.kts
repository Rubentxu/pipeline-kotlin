
// Core.readFile live fixture. Writes a file with the certified

pipeline {
    stages {
        stage("readfile-roundtrip") {
            writeFile("lpr104-readme.txt", "hello-lpr-104")
            readFile("lpr104-readme.txt")
            fileExists("lpr104-readme.txt")
            fileExists("lpr104-missing.txt")
            echo("ROUNDTRIP-OK")
            // The two `fileExists` calls above DECLARE the checks: the eager
            sh("test -f lpr104-readme.txt && grep -q hello-lpr-104 lpr104-readme.txt")
            sh("test ! -e lpr104-missing.txt")
        }
    }
}
