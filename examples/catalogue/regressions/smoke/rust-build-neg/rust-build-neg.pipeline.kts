// Caso negativo: build de Rust que falla por E0308 (tipo incompatible).
pipeline {
    stages {
        stage("rust-build-neg") {
            sh("set -e; cd /opt/rust-canary-neg && (cargo build 2> /workspace/out/har010-neg.stderr; echo exit=$? > /workspace/out/har010-neg.exit) || true; test -s /workspace/out/har010-neg.stderr; grep -qE 'error\\[(E[0-9]+)\\]' /workspace/out/har010-neg.stderr || (echo 'expected E-level diagnostic not found'; cat /workspace/out/har010-neg.stderr; exit 1)")
        }
    }
}
