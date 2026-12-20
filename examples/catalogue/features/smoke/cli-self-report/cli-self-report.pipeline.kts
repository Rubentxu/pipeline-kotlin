
// The product, asked about itself.

val product = System.getenv("PIPELINEK_E2E_PRODUCT")
    ?: error("PIPELINEK_E2E_PRODUCT is not set: this scenario must run under examples/run.sh")

pipeline {
    stages {
        stage("self-report") {
            // The health report, for a directory the product CAN write into.
            sh(
                """
                mkdir -p 'probe/NOT WRITABLE'
                (cd 'probe/NOT WRITABLE' && '${product}' doctor) > doctor-writable.txt 2>&1
                echo ${'$'}? > doctor-writable.code
                if [ "$(cat doctor-writable.code)" = "0" ]; then
                    echo DOCTOR_HEALTHY_EXIT
                else
                    echo "the doctor answered $(cat doctor-writable.code) for a directory it can write into" >&2
                    echo LEG_doctor_healthy_exit
                fi
                if grep -qF '(writable)' doctor-writable.txt; then
                    echo DOCTOR_SAID_WRITABLE
                else
                    echo "the doctor did not report the directory as writable:" >&2
                    cat doctor-writable.txt >&2
                    echo LEG_doctor_said_writable
                fi
                """.trimIndent(),
            )

            // The health report, for a directory NOBODY can write into. The
            sh(
                """
                if [ ! -d /proc ]; then
                    echo "this machine has no directory nobody can write into, so the report cannot be asked about one" >&2
                    echo LEG_doctor_defective_exit
                    echo LEG_doctor_said_unwritable
                else
                    (cd /proc && '${product}' doctor) > doctor-unwritable.txt 2>&1
                    echo ${'$'}? > doctor-unwritable.code
                    if [ "$(cat doctor-unwritable.code)" = "2" ]; then
                        echo DOCTOR_DEFECTIVE_EXIT
                    else
                        echo "the doctor answered $(cat doctor-unwritable.code) for a directory nobody can write into" >&2
                        cat doctor-unwritable.txt >&2
                        echo LEG_doctor_defective_exit
                    fi
                    if grep -qF '(NOT WRITABLE)' doctor-unwritable.txt; then
                        echo DOCTOR_SAID_UNWRITABLE
                    else
                        echo "the doctor did not report the directory as unwritable:" >&2
                        cat doctor-unwritable.txt >&2
                        echo LEG_doctor_said_unwritable
                    fi
                fi
                """.trimIndent(),
            )

            // The cache of compiled scripts: where it is, and what the
            sh(
                """
                '${product}' doctor > doctor-cache.txt 2>&1
                line="$(grep -F 'script-cache:' doctor-cache.txt || true)"
                if [ -z "${'$'}line" ]; then
                    echo "the report does not say where the cache of compiled scripts is:" >&2
                    cat doctor-cache.txt >&2
                    echo LEG_doctor_cache_not_reported
                else
                    if [ -n "${'$'}PIPELINEK_SCRIPT_CACHE_DIR" ]; then
                        case "${'$'}line" in
                            *"${'$'}PIPELINEK_SCRIPT_CACHE_DIR"*) echo DOCTOR_NAMES_THE_CACHE ;;
                            *)
                                echo "the report names a cache directory that is not the one this run was given:" >&2
                                echo "${'$'}line" >&2
                                echo LEG_doctor_cache_wrong_place
                                ;;
                        esac
                    else
                        echo DOCTOR_NAMES_THE_CACHE
                    fi
                    case "${'$'}line" in
                        *"(private"*|*"NOT USED"*) echo DOCTOR_SAYS_WHETHER_IT_IS_USED ;;
                        *)
                            echo "the report does not say whether the cache will be used:" >&2
                            echo "${'$'}line" >&2
                            echo LEG_doctor_cache_no_decision
                            ;;
                    esac
                fi
                """.trimIndent(),
            )

            // The catalogue a consumer reads by value. Three things about it:
            sh(
                """
                '${product}' capabilities > capabilities.json 2>&1
                echo ${'$'}? > capabilities.code
                if [ "$(cat capabilities.code)" = "0" ] && [ "$(wc -l < capabilities.json)" = "1" ]; then
                    echo CAPABILITIES_ONE_LINE
                else
                    echo "the catalogue is not one line of JSON:" >&2
                    cat capabilities.json >&2
                    echo LEG_capabilities_not_one_line
                fi
                if grep -qF '"schema":"pipelinek.capabilities/2"' capabilities.json; then
                    echo CAPABILITIES_SCHEMA_V2
                else
                    echo "the catalogue does not announce the vocabulary version it publishes:" >&2
                    cat capabilities.json >&2
                    echo LEG_capabilities_schema
                fi
                grep -oE '"status":"[A-Z]+"' capabilities.json | sort -u > statuses.txt
                printf '%s\n' '"status":"DEPRECATED"' '"status":"EXPERIMENTAL"' '"status":"PUBLISHED"' > expected-statuses.txt
                if cmp -s expected-statuses.txt statuses.txt; then
                    echo CAPABILITIES_ONE_VOCABULARY
                else
                    echo "the published status vocabulary is not the one this build promises:" >&2
                    diff -u expected-statuses.txt statuses.txt >&2
                    echo LEG_capabilities_vocabulary
                fi
                """.trimIndent(),
            )

            // One build, one version, three faces of it. The version a person
            sh(
                """
                '${product}' version | sed -n 's/^pipeline //p' > version.txt
                '${product}' sdk-info | grep -oE '"version":"[^"]+"' | head -1 | cut -d'"' -f4 > sdk-version.txt
                grep -oE '"version":"[^"]+"' capabilities.json | head -1 | cut -d'"' -f4 > capabilities-version.txt
                if cmp -s version.txt sdk-version.txt && cmp -s version.txt capabilities-version.txt; then
                    echo ONE_VERSION_THREE_FACES
                else
                    echo "the three faces of the version disagree: version=$(cat version.txt) sdk-info=$(cat sdk-version.txt) capabilities=$(cat capabilities-version.txt)" >&2
                    echo LEG_version_faces_disagree
                fi
                """.trimIndent(),
            )
        }

        // The codes the product answers a REFUSED request with.
        stage("refusal-codes") {
            sh(
                """
                '${product}' validate --no-such-option > refusal.txt 2>&1
                echo ${'$'}? > refusal.code
                if [ "$(cat refusal.code)" = "2" ]; then
                    echo REFUSAL_ANSWERS_INVALID_ARGUMENT
                else
                    echo "the product answered $(cat refusal.code) for an option it does not understand:" >&2
                    cat refusal.txt >&2
                    echo LEG_refusal_answers_invalid_argument
                fi
                """.trimIndent(),
            )

            sh(
                """
                '${product}' validate --sandbox-profile os > capability.txt 2>&1
                echo ${'$'}? > capability.code
                if [ "$(cat capability.code)" = "4" ]; then
                    echo MISSING_CAPABILITY_ANSWERS_RUNTIME_NOT_AVAILABLE
                else
                    echo "the product answered $(cat capability.code) for a capability this build does not carry:" >&2
                    cat capability.txt >&2
                    echo LEG_missing_capability_answers_runtime_not_available
                fi
                """.trimIndent(),
            )
        }

        // The operations of THIS run, with the identity a consumer reads.
        stage("operations") {
            parallel {
                branch("a") { sh("""echo 'BRANCH_A_MARKER'""") }
                branch("b") { sh("""echo 'BRANCH_B_MARKER'""") }
            }
        }

        stage("operations-are-addressable") {
            sh(
                """
                control="${'$'}PIPELINEK_E2E_CONTROL"
                run_id=""
                for record in "${'$'}control"/last-run/*; do
                    [ -f "${'$'}record" ] || continue
                    run_id="$(head -1 "${'$'}record")"
                    break
                done
                if [ -z "${'$'}run_id" ]; then
                    echo "the run left no record of itself, so its operations cannot be asked about" >&2
                    echo LEG_no_run_record
                    exit 1
                fi
                listing="$('${product}' operations "${'$'}run_id" --control-root "${'$'}control" 2>/dev/null)"
                if [ -z "${'$'}listing" ]; then
                    echo "the product named no operation for a run that committed output" >&2
                    echo LEG_operations_empty
                    exit 1
                fi
                a_operations=0
                b_operations=0
                mixed=0
                while IFS= read -r operation; do
                    [ -n "${'$'}operation" ] || continue
                    bytes="$('${product}' console --control-dir "${'$'}control" "${'$'}run_id" "${'$'}operation" 2>/dev/null)"
                    has_a=0
                    has_b=0
                    case "${'$'}bytes" in *BRANCH_A_MARKER*) has_a=1 ;; esac
                    case "${'$'}bytes" in *BRANCH_B_MARKER*) has_b=1 ;; esac
                    a_operations=$((a_operations + has_a))
                    b_operations=$((b_operations + has_b))
                    if [ "${'$'}has_a" = 1 ] && [ "${'$'}has_b" = 1 ]; then mixed=1; fi
                done <<<"${'$'}listing"
                if [ "${'$'}a_operations" = 1 ] && [ "${'$'}b_operations" = 1 ] && [ "${'$'}mixed" = 0 ]; then
                    echo OPERATIONS_ADDRESS_THEIR_OWN_BYTES
                else
                    echo "the published identities do not address the operations they name: ${'$'}a_operations operation(s) carried the first branch, ${'$'}b_operations the second, and ${'$'}mixed carried both" >&2
                    echo LEG_operations_address
                fi

                # A DIFFERENT identity that lands in the SAME directory.
                #
                # The plane files a stream under a FOLDED name, and the fold is lossy: two
                # identities that differ only in a character the fold replaces land in ONE
                # directory. The bytes there belong to one of them, and the other must not be able
                # to read them — the neighbour's bytes are not an answer to this question, and
                # returning them is a silent wrong answer rather than an error.
                #
                # The twin is built WITHOUT assuming what an identity looks like: every character
                # the fold replaces is replaced, so the twin is a different identity whose folded
                # name is the same one.
                #
                # It lives in THIS block on purpose: the listing is read here, and a check that
                # had to fetch it again in another shell would be a check that could ask about
                # nothing and still pass.
                twins_asked=0
                folded_neighbour_bytes=0
                while IFS= read -r operation; do
                    [ -n "${'$'}operation" ] || continue
                    twin="$(printf '%s' "${'$'}operation" | sed 's/[^A-Za-z0-9._-]/_/g')"
                    [ "${'$'}twin" = "${'$'}operation" ] && continue
                    twins_asked=$((twins_asked + 1))
                    bytes="$('${product}' console --control-dir "${'$'}control" "${'$'}run_id" "${'$'}twin" 2>&1)"
                    case "${'$'}bytes" in
                        *BRANCH_A_MARKER*|*BRANCH_B_MARKER*) folded_neighbour_bytes=1 ;;
                    esac
                done <<<"${'$'}listing"
                if [ "${'$'}twins_asked" -ge 1 ] && [ "${'$'}folded_neighbour_bytes" = 0 ]; then
                    echo FOLDED_IDENTITY_GETS_NO_NEIGHBOUR_BYTES
                elif [ "${'$'}twins_asked" -lt 1 ]; then
                    echo "the published identities carry no character a folded name could replace, so this check could not be asked" >&2
                    echo LEG_folded_identity_never_asked
                else
                    echo "an identity that folds onto another one's directory read its bytes" >&2
                    echo LEG_folded_identity_neighbour_bytes
                fi
                """.trimIndent(),
            )
        }
    }
}
