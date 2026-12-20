// 08-observer-death-does-not-kill-the-producer.pipeline.kts — the observer dies; the run does not.

val root = System.getenv("PIPELINEK_E2E_ROOT")
    ?: error("PIPELINEK_E2E_ROOT is not set: this scenario must run under examples/run.sh")
val control = System.getenv("PIPELINEK_E2E_CONTROL")
    ?: error("PIPELINEK_E2E_CONTROL is not set: this scenario must run under examples/run.sh")
val product = System.getenv("PIPELINEK_E2E_PRODUCT")
    ?: error("PIPELINEK_E2E_PRODUCT is not set: this scenario must run under examples/run.sh")

// The run's own id. The producer recorded it before the script was even evaluated, because
val runId = java.io.File(control, "last-run")
    .listFiles()
    ?.filter { it.isFile }
    ?.sortedBy { it.name }
    ?.mapNotNull { record -> record.readLines().firstOrNull { line -> line.isNotBlank() } }
    ?.firstOrNull()
    ?: error("the producer left no run id, so there is nothing to observe")

// The journal this run writes to, and the file the observer's own output goes to. Both are
val journal = java.io.File(root, "events.db").path
val observerOut = java.io.File(root, "observer.out").path

pipeline {
    stages {
        stage("observe") {
            // The observer starts here, through the product's own door. It is detached into a
            sh(
                """
                setsid env -u PIPELINE_OP_COOKIE -u DURABLE_SH_COOKIE -u DURABLE_SH_OPID '${product}' events '${runId}' --db '${journal}' --follow > '${observerOut}' 2>&1 < /dev/null &
                attempt=0
                while (( attempt < 100 )); do
                    if command grep -q '"kind":' '${observerOut}' 2>/dev/null; then
                        exit 0
                    fi
                    attempt=${'$'}(( attempt + 1 ))
                    sleep 0.2
                done
                echo 'the observer never delivered a fact of this run; it said:' >&2
                command cat '${observerOut}' >&2 || true
                exit 1
                """.trimIndent(),
            )

            // The observer dies here: SIGKILL, in mid-flight, with the producer running.
            sh(
                """
                observer_pids() {
                    local record cmd pid
                    for record in ${'$'}(command grep -l -z -F -- '--follow' /proc/[0-9]*/cmdline 2>/dev/null); do
                        cmd=${'$'}(tr '\0' ' ' < "${'$'}record" 2>/dev/null) || continue
                        case "${'$'}cmd" in
                            *'${journal}'*) pid="${'$'}{record#/proc/}"; printf '%s\n' "${'$'}{pid%/cmdline}" ;;
                        esac
                    done
                }
                victims=${'$'}(observer_pids)
                if [[ -z "${'$'}victims" ]]; then
                    echo 'no process is following this run, so there was nothing to kill' >&2
                    exit 1
                fi
                for pid in ${'$'}victims; do
                    kill -9 "${'$'}pid" 2>/dev/null || true
                done
                attempt=0
                while (( attempt < 20 )); do
                    survivors=${'$'}(observer_pids)
                    if [[ -z "${'$'}survivors" ]]; then
                        exit 0
                    fi
                    attempt=${'$'}(( attempt + 1 ))
                    sleep 0.5
                done
                echo 'the observer survived the kill; these processes still follow the run:' >&2
                printf '%s\n' "${'$'}survivors" >&2
                exit 1
                """.trimIndent(),
            )

            // And the producer is still here: this step runs AFTER the observer died.
            sh("echo 'the producer survived the death of its observer'")
        }
    }
}
