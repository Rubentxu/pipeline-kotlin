// The subject is the container's ROOT filesystem: it has to refuse a
pipeline {
    stages {
        stage("root") {
            sh("mkdir -p /workspace/out; if printf 'x' > /etc/canary-readonly-probe 2>/dev/null; then echo 'ROOT-WAS-WRITABLE'; exit 1; else printf 'root refused the write\\n' > /workspace/out/canary-readonly.txt; fi")
        }
    }
}
