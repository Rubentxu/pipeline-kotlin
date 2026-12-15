
// The subject is a milestone step reached through the open registry rather than
pipeline {
    stages {
        stage("milestones") {
            echo("pre-1")
            milestone(ordinal = 1, label = "post-error")
            echo("between")
            milestone(ordinal = 2, label = "post-build")
            echo("post-2")
        }
    }
}
