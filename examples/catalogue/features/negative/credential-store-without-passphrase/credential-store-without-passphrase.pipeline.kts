// El sujeto: una corrida que ENLAZA una credencial no puede abrir el store

// Shell variable expansion inside a string. The correct Kotlin escape is

pipeline {
    stages {
        stage("the-door-without-a-key") {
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
