// The subject is the TOOLCHAIN the image provides: it has to be there,
pipeline {
    stages {
        stage("tools") {
            sh("mkdir -p /workspace/out && python3 --version > /workspace/out/canary-python3.txt 2>&1 && cargo --version > /workspace/out/canary-cargo.txt 2>&1 && test -s /workspace/out/canary-python3.txt && test -s /workspace/out/canary-cargo.txt")
        }
    }
}
