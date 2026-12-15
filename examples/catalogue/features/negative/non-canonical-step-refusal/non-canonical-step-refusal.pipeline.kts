
// THE GUARANTEE UNDER TRIAL
import dev.rubentxu.pipeline.v2.domain.PluginStepId
import dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue

pipeline {
    stages {
        stage("never-runs") {
            // A plugin key no plugin claims: the run cannot be executed by the
            registryStep(PluginStepId("custom.notCanonical"), EncodedStepValue("{}"))
        }
    }
}
