// The `error` Step is the subject: it must fail the run. An exit-0
import dev.rubentxu.pipeline.v2.domain.FailureKind
pipeline {
    stages {
        stage("error-step") {
            error("test error message", failureKind = FailureKind.USER)
        }
    }
}
