// Regresion externa del defecto "workspace contract" en PipelineK.
pipeline {
    stages {
        stage("dir-nested-3") {
            dir("a/b/c") {
                sh("mkdir -p /workspace/out && pwd > /workspace/out/wu-rp-053-cwd-a-b-c.txt && grep -q '/workspace/a/b/c' /workspace/out/wu-rp-053-cwd-a-b-c.txt && printf 'one\\ntwo\\nthree\\n' > file.txt && test -f file.txt && cat file.txt | wc -l > /workspace/out/wu-rp-053-lines.txt && test \"$(cat /workspace/out/wu-rp-053-lines.txt)\" = \"3\"")
            }
        }
        stage("read-cross-stage") {
            sh("cat /workspace/a/b/c/file.txt > /workspace/out/wu-rp-053-readback.txt && grep -qx one /workspace/out/wu-rp-053-readback.txt")
        }
        stage("parallel-branches") {
            parallel {
                branch("left") {
                    sh("mkdir -p /workspace/out && printf 'left-branch-payload\\n' > /workspace/out/wu-rp-053-branch-left.txt")
                }
                branch("right") {
                    sh("mkdir -p /workspace/out && printf 'right-branch-payload\\n' > /workspace/out/wu-rp-053-branch-right.txt")
                }
            }
        }
        stage("dir-reattach") {
            // Tras las etapas anteriores, cwd deberia estar en /workspace.
            dir("x/y") {
                sh("pwd > /workspace/out/wu-rp-053-cwd-x-y.txt && grep -q '/workspace/x/y' /workspace/out/wu-rp-053-cwd-x-y.txt")
            }
        }
    }
}
