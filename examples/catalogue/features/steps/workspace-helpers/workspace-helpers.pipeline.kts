pipeline {
    stages {
        stage("workspace-helpers") {
            val dir = pwd()
            echo("current dir: " + dir)
            val unix = isUnix()
            echo("is unix: " + unix.toString())
            timestamps {
                // The scope ANNOUNCES itself: it publishes the TimestampsEntered and
                echo("output inside the announced scope")
            }
            // The predicate of a wait is the OUTCOME of the steps its body declares: a
            sh("touch marker-workspace-helpers")
            waitUntil(initialRecurrencePeriod = 100) {
                sh("test -f marker-workspace-helpers && echo READY")
            }
            sh("rm marker-workspace-helpers")
            echo("waitUntil done")
        }
    }
}
