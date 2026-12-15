// E2E archive->query cross-step data path.
pipeline {
    stages {
        stage("seed-then-archive") {
            sh("mkdir -p build/utils/mix && echo 'alpha' > build/utils/mix/a.txt && echo 'beta' > build/utils/mix/b.txt")
            archiveArtifacts(
                artifacts = "build/utils/mix/**",
                // `allowEmptyArchive = true` means an archive step that matched
                allowEmptyArchive = true,
                name = "mix",
            )
            sh("test -s build/utils/mix/a.txt && test -s build/utils/mix/b.txt")
        }
        stage("query-by-name") {
            artifactQuery("mix")
        }
    }
}
