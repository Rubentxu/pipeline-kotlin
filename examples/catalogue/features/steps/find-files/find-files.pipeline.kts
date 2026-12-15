
// The subject is the SIDE-EFFECT contract of `core-utils.findFiles`. The step is
import dev.rubentxu.pipeline.v2.sdk.utilities.step.findFiles

pipeline {
    stages {
        stage("find-files") {
            // 1) A small tree: one .txt at the top, one in the only
            sh("""
                mkdir -p build/utils/scan/sub
                echo 'one'   > build/utils/scan/a.txt
                echo 'two'   > build/utils/scan/b.dat
                echo 'three' > build/utils/scan/sub/c.txt
                echo 'four'  > build/utils/scan/sub/d.txt
            """.trimIndent())

            // 2) Snapshot A: every file under the base, content-hashed,
            sh("""
                (cd build/utils/scan && find . -type f -print0 \
                    | LC_ALL=C sort -z \
                    | xargs -0 sha256sum) > snapshot.before
            """.trimIndent())

            // 3) Three glob shapes against the same tree. The first two
            findFiles(base = "build/utils/scan", glob = "*.txt")
            findFiles(base = "build/utils/scan", glob = "**/*.txt")
            findFiles(base = "build/utils/scan", glob = "**/*.nope")

            // 4) Snapshot B, identical recipe. Diff is the assertion.
            sh("""
                (cd build/utils/scan && find . -type f -print0 \
                    | LC_ALL=C sort -z \
                    | xargs -0 sha256sum) > snapshot.after
            """.trimIndent())

            //    No file was created, deleted, or modified: any of those
            sh("diff -u snapshot.before snapshot.after")

            //    The four files written in step 1 are still the four files
            sh("test \"$(find build/utils/scan -type f | wc -l)\" -eq 4")
        }
    }
}
