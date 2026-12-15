
// The subject is the operator's trust policy over a plugin they bring.
import example.uppercase.uppercase

pipeline {
    stages {
        stage("External") {
            uppercase("hello")
        }
    }
}
