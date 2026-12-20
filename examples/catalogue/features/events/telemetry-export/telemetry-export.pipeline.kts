
// The telemetry export, at the boundary a consumer actually reaches it.

val product = System.getenv("PIPELINEK_E2E_PRODUCT")
    ?: error("PIPELINEK_E2E_PRODUCT is not set: this scenario must run under examples/run.sh")

pipeline {
    stages {
        stage("telemetry") {
            // The nested run: three branches inside one stage, so a span id
            sh(
                """
                cat > inner.pipeline.kts <<'INNER'
                pipeline {
                    stages {
                        stage("branches") {
                            parallel {
                                branch("a") { echo("branch-a") }
                                branch("b") { echo("branch-b") }
                                branch("c") { echo("branch-c") }
                            }
                        }
                    }
                }
                INNER
                nested=0
                '${product}' run --isolated --db telemetry.db --control-root telemetry-control inner.pipeline.kts > inner.out 2> inner.err || nested=${'$'}?
                if [ "${'$'}nested" != "0" ]; then
                    echo "the nested run failed with ${'$'}nested:" >&2
                    cat inner.err >&2
                    echo LEG_telemetry_nested_run
                else
                    run_id=""
                    for record in telemetry-control/last-run/*; do
                        [ -f "${'$'}record" ] || continue
                        run_id="${'$'}(head -1 "${'$'}record")"
                        break
                    done
                    if [ -z "${'$'}run_id" ]; then
                        echo "the nested run left no run id in its own control root" >&2
                        echo LEG_telemetry_nested_run
                    else
                        echo "${'$'}run_id" > run-id.txt
                    fi
                fi
                """.trimIndent(),
            )

            // The export, line by line. Every line has to name the trace it
            sh(
                """
                run_id="${'$'}(cat run-id.txt 2>/dev/null || true)"
                if [ -z "${'$'}run_id" ]; then
                    echo "there is no finished run to export" >&2
                    echo LEG_telemetry_export
                else
                    export_code=0
                    '${product}' inspect "${'$'}run_id" --db telemetry.db --telemetry > telemetry.jsonl 2> telemetry.err || export_code=${'$'}?
                    if [ "${'$'}export_code" != "0" ]; then
                        echo "the export failed with ${'$'}export_code:" >&2
                        cat telemetry.err >&2
                        echo LEG_telemetry_export
                    else
                        trace="${'$'}(sed -n 's/.*"traceId":"\([0-9a-f]\{32\}\)".*/\1/p' telemetry.jsonl | head -1)"
                        echo "${'$'}trace" > trace-id.txt
                        total="${'$'}(grep -c . telemetry.jsonl || true)"
                        named="${'$'}(grep -c "\"traceId\":\"${'$'}trace\"" telemetry.jsonl || true)"
                        if [ -n "${'$'}trace" ] && [ "${'$'}total" = "${'$'}named" ]; then
                            echo TELEMETRY_EVERY_LINE_NAMES_THE_TRACE
                        else
                            echo "${'$'}named of ${'$'}total lines name the trace ${'$'}trace" >&2
                            echo LEG_telemetry_every_line_names_the_trace
                        fi
                        spans="${'$'}(grep '"name":"pipelinek.step"' telemetry.jsonl | sed -n 's/.*"spanId":"\([0-9a-f]\{16\}\)".*/\1/p' | sort -u | wc -l)"
                        if [ "${'$'}spans" -ge 3 ]; then
                            echo TELEMETRY_BRANCHES_HAVE_A_SPAN_EACH
                        else
                            echo "the three branches share ${'$'}spans spans" >&2
                            echo LEG_telemetry_branches_have_a_span_each
                        fi
                    fi
                fi
                """.trimIndent(),
            )

            // The same export, rendered in the OpenTelemetry shape: two
            sh(
                """
                run_id="${'$'}(cat run-id.txt 2>/dev/null || true)"
                trace="${'$'}(cat trace-id.txt 2>/dev/null || true)"
                otlp_code=0
                '${product}' inspect "${'$'}run_id" --db telemetry.db --telemetry --otlp > otlp.json 2> otlp.err || otlp_code=${'$'}?
                if [ "${'$'}otlp_code" != "0" ]; then
                    echo "the OTLP rendering failed with ${'$'}otlp_code:" >&2
                    cat otlp.err >&2
                    echo LEG_telemetry_otlp
                else
                    if grep -q "resourceSpans" otlp.json && grep -q "\"traceId\":\"${'$'}trace\"" otlp.json; then
                        echo TELEMETRY_OTLP_CARRIES_THE_TRACE
                    else
                        echo "the OTLP document does not carry the trace ${'$'}trace" >&2
                        echo LEG_telemetry_otlp_carries_the_trace
                    fi
                    if grep -q "resourceMetrics" otlp.json; then
                        echo TELEMETRY_OTLP_CARRIES_THE_METRICS
                    else
                        echo "the OTLP document carries no metric" >&2
                        echo LEG_telemetry_otlp_carries_the_metrics
                    fi
                    documents="${'$'}(grep -c . otlp.json || true)"
                    spans_line="${'$'}(sed -n '1p' otlp.json)"
                    metrics_line="${'$'}(sed -n '2p' otlp.json)"
                    standard=1
                    if [ "${'$'}documents" != "2" ]; then standard=0; fi
                    if ! printf '%s' "${'$'}spans_line" | grep -q "resourceSpans"; then standard=0; fi
                    if printf '%s' "${'$'}spans_line" | grep -q "resourceMetrics"; then standard=0; fi
                    if ! printf '%s' "${'$'}metrics_line" | grep -q "resourceMetrics"; then standard=0; fi
                    if printf '%s' "${'$'}metrics_line" | grep -q "resourceSpans"; then standard=0; fi
                    if ! printf '%s' "${'$'}spans_line" | grep -q "\"key\":\"telemetry.source\",\"value\":{\"stringValue\":\"historical\"}"; then standard=0; fi
                    if ! printf '%s' "${'$'}metrics_line" | grep -q "\"key\":\"telemetry.source\",\"value\":{\"stringValue\":\"historical\"}"; then standard=0; fi
                    if [ "${'$'}standard" = "1" ]; then
                        echo TELEMETRY_OTLP_IS_TWO_STANDARD_DOCUMENTS
                    else
                        echo "the OTLP export is ${'$'}documents documents, and not two standard ones" >&2
                        echo LEG_telemetry_otlp_is_two_standard_documents
                    fi
                fi
                """.trimIndent(),
            )

            // The shape asked for on its own: it renders the telemetry
            sh(
                """
                run_id="${'$'}(cat run-id.txt 2>/dev/null || true)"
                refuse=0
                '${product}' inspect "${'$'}run_id" --db telemetry.db --otlp > refuse.out 2> refuse.err || refuse=${'$'}?
                if [ "${'$'}refuse" != "0" ] && grep -q -- "--telemetry" refuse.err; then
                    echo TELEMETRY_OTLP_ALONE_IS_REFUSED
                else
                    echo "asking for --otlp alone answered ${'$'}refuse:" >&2
                    cat refuse.err >&2
                    echo LEG_telemetry_otlp_alone_is_refused
                fi
                """.trimIndent(),
            )
        }
    }
}
