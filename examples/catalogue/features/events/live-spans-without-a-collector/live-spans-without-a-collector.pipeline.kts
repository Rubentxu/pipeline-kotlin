
// The live spans, with NO collector to receive them.

val product = System.getenv("PIPELINEK_E2E_PRODUCT")
    ?: error("PIPELINEK_E2E_PRODUCT is not set: this scenario must run under examples/run.sh")

pipeline {
    stages {
        stage("live-spans") {
            // The nested program. The step inside the retry counts its own
            sh(
                """
                cat > inner.pipeline.kts <<'INNER'
                pipeline {
                    stages {
                        stage("probe") {
                            retry(3) {
                                sh("echo attempt >> attempts.log && grep -c . attempts.log | sed 's/^/INNER_ATTEMPT_/'")
                                sh("grep -c . attempts.log | grep -qv '^1$'")
                            }
                        }
                    }
                }
                INNER
                """.trimIndent(),
            )

            // The live run: telemetry ON, pointed at a collector that is not
            sh(
                """
                if PIPELINEK_OTEL_ENABLED=true OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:1 OTEL_EXPORTER_OTLP_TIMEOUT=1000 '${product}' run --isolated --db live.db --control-root live-control inner.pipeline.kts > live.out 2> live.err; then
                    echo LIVE_SPANS_RUN_SURVIVES_AN_UNREACHABLE_COLLECTOR
                else
                    echo "the live run failed with the unreachable collector:" >&2
                    cat live.err >&2
                    echo LEG_live_spans_run_survives_an_unreachable_collector
                fi
                """.trimIndent(),
            )

            // The failure of the exporter has to be REPORTED. A run whose
            sh(
                """
                if grep -qi opentelemetry live.err; then
                    echo LIVE_SPANS_THE_EXPORTER_FAILURE_IS_REPORTED
                else
                    echo "the live run said nothing about the exporter that failed:" >&2
                    cat live.err >&2
                    echo LEG_live_spans_the_exporter_failure_is_reported
                fi
                """.trimIndent(),
            )

            // The retry, under the live spans. The second attempt is the
            sh(
                """
                if grep -q INNER_ATTEMPT_2 live.out; then
                    echo LIVE_SPANS_RETRY_HAPPENED_UNDER_THE_LIVE_SPANS
                else
                    echo "the live run did not reach a second attempt:" >&2
                    cat live.out >&2
                    echo LEG_live_spans_retry_happened_under_the_live_spans
                fi
                """.trimIndent(),
            )

            // The quiet run: the same program, with the switch off. It must
            sh(
                """
                if env -u PIPELINEK_OTEL_ENABLED '${product}' run --isolated --db quiet.db --control-root quiet-control inner.pipeline.kts > quiet.out 2> quiet.err; then
                    if grep -q INNER_ATTEMPT_2 quiet.out && ! grep -qi opentelemetry quiet.err; then
                        echo LIVE_SPANS_DISABLED_COSTS_NOTHING
                    else
                        echo "the disabled run did not work, or talked about telemetry:" >&2
                        cat quiet.out >&2
                        cat quiet.err >&2
                        echo LEG_live_spans_disabled_costs_nothing
                    fi
                else
                    echo "the disabled run failed:" >&2
                    cat quiet.err >&2
                    echo LEG_live_spans_disabled_costs_nothing
                fi
                """.trimIndent(),
            )
        }
    }
}
