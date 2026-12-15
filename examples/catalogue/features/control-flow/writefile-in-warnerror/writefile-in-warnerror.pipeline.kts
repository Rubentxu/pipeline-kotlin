
// THE GUARANTEE UNDER TRIAL
pipeline {
    stages {
        stage("writefile-en-warnerror") {
            warnError(message = "aviso sin fallo") {
                sh("printf antes > avisado.txt")
                writeFile(file = "avisado.txt", text = "café", encoding = "UTF-8")
                sh("od -An -tx1 -N5 avisado.txt | tr -d \" \\n\" | grep -qx 636166c3a9 && echo fichero-avisado")
            }
        }
    }
}
