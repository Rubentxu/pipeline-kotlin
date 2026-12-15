
// The subject is an external plugin's step: the DSL resolves a name it does not
import example.uppercase.uppercase

pipeline {
    stages {
        stage("External") {
            uppercase("hello")
        }
    }
}
