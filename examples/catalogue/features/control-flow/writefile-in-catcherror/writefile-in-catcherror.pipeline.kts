
// THE GUARANTEE UNDER TRIAL
pipeline {
    stages {
        stage("writefile-en-catcherror") {
            catchError {
                sh("printf antes > capturado.txt")
                writeFile(file = "capturado.txt", text = "café", encoding = "UTF-8")
                sh("od -An -tx1 -N5 capturado.txt | tr -d \" \\n\" | grep -qx 636166c3a9 && echo fichero-capturado")
            }
        }
    }
}
