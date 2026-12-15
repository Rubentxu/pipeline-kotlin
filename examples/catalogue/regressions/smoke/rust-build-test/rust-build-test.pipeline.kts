// Canary Rust con `cargo build --release` + `cargo test` contra un crate
pipeline {
    stages {
        stage("rust-prepare") {
            sh("set -e; rm -rf /workspace/rust-canary && cp -r /opt/rust-canary /workspace/rust-canary")
        }
        stage("rust-build") {
            sh("set -e; cd /workspace/rust-canary && cargo build --release")
        }
        stage("rust-test") {
            sh("set -e; cd /workspace/rust-canary && cargo test")
        }
        stage("rust-verify") {
            sh("set -e; mkdir -p /workspace/out && sha256sum /workspace/rust-canary/target/release/rust-canary | tee /workspace/out/har010-binary.sha256 && /workspace/rust-canary/target/release/rust-canary | grep -q 'rust-canary 3' && cargo --version | tee /workspace/out/har010-cargo-version.txt")
        }
    }
}
