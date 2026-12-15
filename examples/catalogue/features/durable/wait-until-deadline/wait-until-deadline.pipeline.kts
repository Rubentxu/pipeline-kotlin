
// 23-wait-until-deadline.pipeline.kts — a waitUntil whose condition never holds ENDS.

pipeline {
    stages {
        stage("wait-until-deadline") {
            waitUntil(initialRecurrencePeriod = 50L, maxBackoffMs = 200L) {
                sh("false")
            }
        }
    }
}
