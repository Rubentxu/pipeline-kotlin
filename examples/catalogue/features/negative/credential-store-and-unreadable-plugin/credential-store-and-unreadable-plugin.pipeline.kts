// El sujeto: cuando DOS cosas están mal a la vez, la corrida dice UNA sola

// Shell variable expansion inside a string. The correct Kotlin escape is

pipeline {
    stages {
        stage("two-things-wrong-at-once") {
            withCredentials(listOf(
                StepSpec.CredentialsBinding.string(
                    "door-creds",
                    "API_KEY"
                )
            )) {
                sh("test -n \"\${API_KEY}\" && echo THE_BINDING_RESOLVED")
            }
        }
    }
}
