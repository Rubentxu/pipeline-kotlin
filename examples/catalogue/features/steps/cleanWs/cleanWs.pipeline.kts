// The effect of `cleanWs` is an ABSENCE: the matched paths must be gone. A
pipeline {
    stages {
        stage("cleanws-step") {
            sh("mkdir -p test && touch test/a.txt test/b.txt")
            cleanWs(patterns = listOf("test/**"))
            sh("test ! -e test/a.txt && test ! -e test/b.txt")
        }
    }
}
