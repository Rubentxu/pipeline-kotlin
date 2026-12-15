// Fixture: DSL malformado a propósito. El pipeline debe fallar con
pipeline {
    stages {
        stage("broken-stage") {
            stepInexistente("esto no existe en ninguna version")
        // bloque stages sin cerrar deliberadamente
}
