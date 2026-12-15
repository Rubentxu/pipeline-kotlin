// The subject is a READ-ONLY step: enumerating files must not change the
import dev.rubentxu.pipeline.v2.sdk.utilities.step.findFiles

pipeline {
    stages {
        stage("find") {
            sh("mkdir -p tree/sub && printf 'one\\n' > tree/a.txt && printf 'two\\n' > tree/sub/b.txt && printf 'three\\n' > tree/sub/c.dat")
            sh("(cd tree && find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum) > snapshot.before")
            findFiles(base = "tree", glob = "**/*.txt")
            findFiles(base = "tree", glob = "**/*.nope")
            sh("(cd tree && find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum) > snapshot.after")
            sh("diff -u snapshot.before snapshot.after && test \"$(find tree -type f | wc -l)\" -eq 3")
            sh("mkdir -p /workspace/out && cp snapshot.after /workspace/out/canary-findfiles.txt")
        }
    }
}
