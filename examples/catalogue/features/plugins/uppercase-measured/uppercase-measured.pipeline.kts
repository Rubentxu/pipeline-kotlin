
// The subject is an external plugin's step that asks the RUNTIME to observe its own work.
import example.uppercase.uppercaseMeasured

pipeline {
    stages {
        stage("External") {
            uppercaseMeasured("hello")
        }
    }
}
