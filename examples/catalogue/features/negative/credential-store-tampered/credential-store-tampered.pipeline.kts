// El sujeto: un store de credenciales que NO pasa su propia comprobación de

// Shell variable expansion inside a string. The correct Kotlin escape is

pipeline {
    stages {
        stage("the-store-that-opens") {
            withCredentials(listOf(
                StepSpec.CredentialsBinding.string(
                    "door-creds",
                    "API_KEY"
                )
            )) {
                sh("test -n \"\${API_KEY}\" && echo THE_INTACT_STORE_OPENED")
            }
        }
    }
}
