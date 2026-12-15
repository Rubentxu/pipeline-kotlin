// Compatibility fixture 10: smoke end-to-end (checkout → build+archive).
pipeline {
    stages {
        stage("checkout") {
            sh("rm -rf repo && mkdir -p repo && cd repo && git init -q . && git config user.email \"$(git config --global user.email)\" && git config user.name \"$(git config --global user.name)\" && echo smoke > README.md && git add . && git commit -qm \"chore(fixture): el contenido que el escenario clona\"")
            sh("git clone repo checkout")
            // `git clone` exits 0 for an empty source repo and for a partial
            sh("test -s checkout/README.md && test \"$(cat checkout/README.md)\" = smoke")
        }
        stage("build") {
            sh("mkdir -p build/libs && echo jar > build/libs/smoke.jar")
            archiveArtifacts(artifacts = "build/libs/*.jar", allowEmptyArchive = false)
        }
    }
}
