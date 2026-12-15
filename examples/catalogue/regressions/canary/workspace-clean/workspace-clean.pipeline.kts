// The subject is an ABSENCE: `cleanWs` removes the paths it matches, and
pipeline {
    stages {
        stage("clean") {
            sh("mkdir -p scratch && printf 'gone\\n' > scratch/gone.txt && printf 'kept\\n' > scratch/kept.txt")
            cleanWs(patterns = listOf("scratch/gone.txt"))
            sh("test ! -e scratch/gone.txt && test -e scratch/kept.txt")
        }
    }
}
