// Ramas contextuales aisladas + side effects caracterizados.
pipeline {
    stages {
        stage("branch-iso") {
            parallel {
                branch("left") {
                    sh("mkdir -p /workspace/out && printf 'left-taken\\n' > /workspace/out/branch-left.txt")
                }
                branch("right") {
                    sh("mkdir -p /workspace/out && printf 'right-taken\\n' > /workspace/out/branch-right.txt")
                }
            }
        }
    }
}
