
// Two platform queries in one scenario: the boolean the platform reports, and
pipeline {
    stages {
        stage("platform-queries") {
            val unix = isUnix()
            if (unix) {
                echo("is unix: true")
            } else {
                echo("is unix: false")
            }

            // The script's return value is the workspace placeholder, and the
            val dir = pwd(tmp = true)
            echo("pwd(tmp=true) is the workspace placeholder: " + (dir == "<workspace>"))

            // The plain call must still work: a change that routed every pwd
            val legacy = pwd()
            echo("pwd() is the workspace placeholder: " + (legacy == "<workspace>"))
        }
    }
}
