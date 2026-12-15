
// The subject is the `sleep` Step: the run must not continue before the
pipeline {
    stages {
        stage("sleep-step") {
            sh("date +%s > sleep-started")
            sleep(1)
            sh("date +%s > sleep-ended")
            sh("test \"$(( $(cat sleep-ended) - $(cat sleep-started) ))\" -ge 1")
            echo("woke")
        }
    }
}
