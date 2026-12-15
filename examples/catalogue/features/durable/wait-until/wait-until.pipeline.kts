// 22-wait-until.pipeline.kts — installed-CLI canary
pipeline {
    stages {
        stage("wait-until") {
            // Setup: create the marker file so the predicate succeeds on the first poll.
            sh("touch marker-wu-g5-restore")
            // Predicate: succeeds immediately because the marker file exists.
            waitUntil(initialRecurrencePeriod = 100L) {
                sh("test -f marker-wu-g5-restore && echo READY")
            }
            // Cleanup: remove the marker file.
            sh("rm marker-wu-g5-restore")
        }
    }
}
