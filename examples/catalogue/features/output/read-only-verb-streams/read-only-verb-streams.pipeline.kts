
// The two streams of a read-only verb, at the boundary of the process.

val product = System.getenv("PIPELINEK_E2E_PRODUCT")
    ?: error("PIPELINEK_E2E_PRODUCT is not set: this scenario must run under examples/run.sh")

pipeline {
    stages {
        stage("streams") {
            // The catalogue. The answer goes to stdout and NOTHING goes to
            sh(
                """
                '${product}' capabilities > capabilities.out 2> capabilities.err
                echo ${'$'}? > capabilities.code

                if [ "$(cat capabilities.code)" = "0" ] && grep -qF '"schema":"pipelinek.capabilities/2"' capabilities.out; then
                    if [ -s capabilities.err ]; then
                        echo "the catalogue answered and stderr carried something too:" >&2
                        cat capabilities.err >&2
                        echo LEG_capabilities_stderr_not_empty
                    else
                        echo CAPABILITIES_ANSWER_ON_STDOUT
                    fi
                else
                    echo "the catalogue did not answer on stdout with its own schema:" >&2
                    cat capabilities.out >&2
                    cat capabilities.err >&2
                    echo LEG_capabilities_answer_not_on_stdout
                fi

                '${product}' capabilities --view > refusal.out 2> refusal.err
                echo ${'$'}? > refusal.code

                if [ "$(cat refusal.code)" = "2" ] && grep -qF -- '--view' refusal.err; then
                    if [ -s refusal.out ]; then
                        echo "the refusal reached stderr and stdout carried something too:" >&2
                        cat refusal.out >&2
                        echo LEG_refusal_stdout_not_empty
                    else
                        echo CAPABILITIES_REFUSAL_ON_STDERR
                    fi
                else
                    echo "the refusal did not reach stderr naming the option it did not understand:" >&2
                    cat refusal.out >&2
                    cat refusal.err >&2
                    echo LEG_refusal_not_on_stderr
                fi
                """.trimIndent(),
            )

            // The other two answering verbs, the same question asked of them.
            sh(
                """
                '${product}' sdk-info > sdk-info.out 2> sdk-info.err
                echo ${'$'}? > sdk-info.code
                if [ "$(cat sdk-info.code)" = "0" ] && grep -qF '"schema":"pipelinek.sdk/1"' sdk-info.out && [ ! -s sdk-info.err ]; then
                    echo SDK_INFO_ANSWER_ON_STDOUT
                else
                    echo "the SDK coordinates did not answer on stdout with nothing else on stderr:" >&2
                    cat sdk-info.out >&2
                    cat sdk-info.err >&2
                    echo LEG_sdk_info_answer_not_on_stdout
                fi

                '${product}' doctor > doctor.out 2> doctor.err
                if [ -s doctor.out ] && [ ! -s doctor.err ]; then
                    echo DOCTOR_ANSWER_ON_STDOUT
                else
                    echo "the health report did not answer on stdout with nothing else on stderr:" >&2
                    cat doctor.out >&2
                    cat doctor.err >&2
                    echo LEG_doctor_answer_not_on_stdout
                fi
                """.trimIndent(),
            )
        }
    }
}
