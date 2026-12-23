// GENERATED-DIVERGENTE from pipelinek-fabric-examples/pipelines/petclinic-maven.pipeline.kts at c1a431f — do not edit the body by hand; regenerate with tools/petclinic-source.py sync (body pinned divergente in tools/petclinic-source.pin.json)
// A real Maven project is built, tested, published and raised in an ephemeral staging.
// Minimum engine: PipelineK main after the 0.109.0 release, built from source (0.109.0 train; this tree's main is the compatible version); the published 0.109.0 runtime does not compile this script (required/range/paramValue).
pipeline {
    // The parameters the pipeline declares it accepts: the name, the type and, for the two numbers, the range.
    parameters {
        string("APP_SOURCE_URL", required = false)
        string("APP_SOURCE_COMMIT", required = false)
        string("COVERAGE_MIN", required = false) { range(0, 100) }
        string("IMAGE_REGISTRY", required = false)
        string("IMAGE_PULL_REGISTRY", required = false)
        string("IMAGE_REPOSITORY", required = false)
        string("IMAGE_TAG", required = false)
        string("BASE_IMAGE", required = false)
        string("STAGING_NAMESPACE", required = false)
        string("STAGING_SERVICE", required = false)
        string("STAGING_PORT", required = false) { range(1, 65535) }
    }

    stages {
        stage("prepare") {
            sh("""
                set -eu
                mkdir -p "${'$'}LAB_DIR/home"
                cat > "${'$'}LAB_DIR/env.sh" <<'HELPER'
                #!/bin/sh
                # The home of the build is in the volume the deployment granted. The root of
                # the image is read-only: a Maven that wrote its distribution under the home of
                # the user would fail on a home it cannot write.
                export HOME=${'$'}LAB_DIR/home
                export MAVEN_USER_HOME=${'$'}LAB_DIR/home/.m2
                HELPER
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR"
                rm -rf project
                git clone --quiet "${'$'}APP_SOURCE_URL" project
                cd project
                git checkout --quiet "${'$'}APP_SOURCE_COMMIT"
                echo source-commit=${'$'}(git rev-parse HEAD)
                cat > "${'$'}LAB_DIR/summary.sh" <<'HELPER'
                #!/bin/sh
                # The counts of a surefire log: the tests, the failures, the errors and the skipped.
                # The totals line is the one without a time: the line of every class carries one.
                # A failed build logs it at error level and a fully skipped suite at warning level, so all three prefixes count.
                log="$1"
                line=${'$'}(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+${'$'}' "${'$'}log" | tail -1)
                if [ -z "${'$'}line" ]; then
                  echo "the log says nothing about the tests" >&2
                  exit 1
                fi
                echo "${'$'}line" | sed -E 's/^\[(INFO|WARNING|ERROR)\] Tests run: ([0-9]+), Failures: ([0-9]+), Errors: ([0-9]+), Skipped: ([0-9]+)$/\2 \3 \4 \5/'
                HELPER
                chmod +x "${'$'}LAB_DIR/summary.sh"
            """.trimIndent())
        }
        stage("quality") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" validate
                echo quality=ok
            """.trimIndent())
        }
        stage("unit") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                # (0) Isolate this attempt before Maven runs. Surefire does not clear
                # target/surefire-reports between invocations, so an earlier suite's
                # TEST-*.xml would be copied below and counted as this suite's. Move
                # whatever an earlier suite or attempt left in the source directory
                # or in the destination — never delete it: it stays under
                # stale-reports/ for inspection.
                stale_reports="${'$'}LAB_DIR/stale-reports/unit"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}LAB_DIR/reports/unit"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}LAB_DIR/reports/unit"
                maven_log=${'$'}(mktemp "${'$'}{TMPDIR:-/tmp}/pk-mvn.XXXXXXXX")
                trap 'rm -f -- "${'$'}maven_log"' EXIT
                # Capture the Maven status instead of letting the error exit
                # kill the stage at this line: the reports of a red attempt
                # are the evidence of the failure, so whatever XML this
                # attempt produced is copied below BEFORE the exit code is
                # propagated. pipefail and both channels stay as they were:
                # the subshell merges stderr into the log the console reads.
                maven_status=0
                (set -o pipefail; ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="!*IntegrationTests" -DfailIfNoTests=false 2>&1 | tee "${'$'}maven_log") || maven_status=${'$'}?
                summary_status=0
                summary=$(sh "${'$'}LAB_DIR/summary.sh" "${'$'}maven_log") || summary_status=${'$'}?
                if [ "${'$'}summary_status" -eq 0 ]; then
                  set -- ${'$'}summary
                  echo unit-tests=${'$'}1 unit-failures=${'$'}2 unit-errors=${'$'}3 unit-skipped=${'$'}4
                fi
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/unit/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                if [ "${'$'}maven_status" -ne 0 ]; then
                  exit "${'$'}maven_status"
                fi
                if [ "${'$'}summary_status" -ne 0 ]; then
                  exit "${'$'}summary_status"
                fi
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  exit 1
                fi
                if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}4" = "${'$'}1" ]; then
                  echo "the unit suite failed" >&2
                  exit 1
                fi
                if [ "${'$'}1" = "0" ]; then
                  echo "the unit suite ran no test at all" >&2
                  exit 1
                fi
            """.trimIndent())
        }
        stage("integration") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the previous suite's surefire reports aside — never delete
                # them — so only this run's XML can be staged and counted here.
                stale_reports="${'$'}LAB_DIR/stale-reports/integration"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}LAB_DIR/reports/integration"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}LAB_DIR/reports/integration"
                maven_log=${'$'}(mktemp "${'$'}{TMPDIR:-/tmp}/pk-mvn.XXXXXXXX")
                trap 'rm -f -- "${'$'}maven_log"' EXIT
                # Capture the statuses and copy this attempt's XML before
                # propagating any exit code, as in the unit suite.
                maven_status=0
                (set -o pipefail; ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="PetClinicIntegrationTests,CrashControllerIntegrationTests" -DfailIfNoTests=false 2>&1 | tee "${'$'}maven_log") || maven_status=${'$'}?
                summary_status=0
                summary=$(sh "${'$'}LAB_DIR/summary.sh" "${'$'}maven_log") || summary_status=${'$'}?
                if [ "${'$'}summary_status" -eq 0 ]; then
                  set -- ${'$'}summary
                  echo integration-tests=${'$'}1 integration-failures=${'$'}2 integration-errors=${'$'}3 integration-skipped=${'$'}4
                fi
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/integration/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                if [ "${'$'}maven_status" -ne 0 ]; then
                  exit "${'$'}maven_status"
                fi
                if [ "${'$'}summary_status" -ne 0 ]; then
                  exit "${'$'}summary_status"
                fi
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  exit 1
                fi
                if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}4" = "${'$'}1" ]; then
                  echo "the integration suite failed" >&2
                  exit 1
                fi
                if [ "${'$'}1" = "0" ]; then
                  echo "the integration suite ran no test at all" >&2
                  exit 1
                fi
            """.trimIndent())
        }
        stage("containers") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the earlier suites' surefire reports aside — never delete
                # them — so only this run's XML (possibly none, without a container
                # engine) can be staged and counted here.
                stale_reports="${'$'}LAB_DIR/stale-reports/containers"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}LAB_DIR/reports/containers"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}LAB_DIR/reports/containers"
                maven_log=${'$'}(mktemp "${'$'}{TMPDIR:-/tmp}/pk-mvn.XXXXXXXX")
                trap 'rm -f -- "${'$'}maven_log"' EXIT
                # Capture the statuses and copy this attempt's XML before
                # propagating any exit code or verdict, as in the unit
                # suite. An attempt that produced no XML — this suite
                # without a container engine — copies nothing here and is
                # told apart below from a copy that could not be made.
                maven_status=0
                (set -o pipefail; ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="MySqlIntegrationTests" -DfailIfNoTests=false 2>&1 | tee "${'$'}maven_log") || maven_status=${'$'}?
                summary_status=0
                summary=$(sh "${'$'}LAB_DIR/summary.sh" "${'$'}maven_log") || summary_status=${'$'}?
                if [ "${'$'}summary_status" -eq 0 ]; then
                  set -- ${'$'}summary
                  echo containers-tests=${'$'}1 containers-failures=${'$'}2 containers-errors=${'$'}3 containers-skipped=${'$'}4
                fi
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/containers/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                # Verdict table PKH-942, the canonical recipe's single 6-row table (first match wins):
                # 1 Maven != 0 FAILED suite-failed (no-summary-in-log if none); 2 XML unreadable FAILED
                # unparseable-xml-report; 3 valid XML: red or 0 tests FAILED, all skipped NOT_RUN, else RAN;
                # 4 no XML + summary: red or 0 tests FAILED, all skipped NOT_RUN, else FAILED no-xml-report;
                # 5 no XML/no summary + Docker phrase NOT_RUN no-container-engine; 6 else FAILED
                # no-summary-in-log. XML is read by structure (python3): breaks/order/quotes never decide.
                xml_present=no; xml_valid=yes
                xml_tests=0; xml_failures=0; xml_errors=0; xml_skipped=0
                for report in "${'$'}LAB_DIR/reports/containers"/TEST-*.xml; do
                  [ -f "${'$'}report" ] || continue
                  xml_present=yes
                  if counts=${'$'}(python3 - "${'$'}report" <<'PY'
                import sys
                from xml.etree import ElementTree as ET
                try:
                    root = ET.parse(sys.argv[1]).getroot()
                    if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                        raise ValueError('root is not testsuite: ' + root.tag)
                    counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                except Exception as exc:
                    print('unparseable surefire report ' + sys.argv[1] + ': ' + str(exc), file=sys.stderr)
                    sys.exit(1)
                print(*counts)
                PY
                  ); then
                    set -- ${'$'}counts
                    xml_tests=${'$'}((xml_tests + ${'$'}1)); xml_failures=${'$'}((xml_failures + ${'$'}2))
                    xml_errors=${'$'}((xml_errors + ${'$'}3)); xml_skipped=${'$'}((xml_skipped + ${'$'}4))
                  else xml_valid=no; fi
                done
                docker_absent=no
                grep -q "Could not find a valid Docker environment" "${'$'}maven_log" && docker_absent=yes
                summary_line=${'$'}(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: ' "${'$'}maven_log" | tail -1)
                suite=FAILED
                reason=no-xml-report
                verdict=0
                if [ "${'$'}maven_status" -ne 0 ]; then
                  if [ -z "${'$'}summary_line" ]; then reason=no-summary-in-log; else reason=suite-failed; fi
                  verdict=${'$'}maven_status
                elif [ "${'$'}copy_failed" -ne 0 ]; then
                  reason=copy-failed
                  verdict=1
                elif [ "${'$'}xml_present" = yes ] && [ "${'$'}xml_valid" = no ]; then
                  reason=unparseable-xml-report
                  verdict=1
                elif [ "${'$'}xml_present" = yes ]; then
                  echo containers-tests=${'$'}xml_tests containers-failures=${'$'}xml_failures containers-errors=${'$'}xml_errors containers-skipped=${'$'}xml_skipped
                  if [ "${'$'}xml_failures" != "0" ] || [ "${'$'}xml_errors" != "0" ]; then
                    reason=suite-failed; verdict=1
                  elif [ "${'$'}xml_tests" = "0" ]; then
                    reason=no-tests-in-report; verdict=1
                  elif [ "${'$'}xml_skipped" = "${'$'}xml_tests" ]; then
                    suite=NOT_RUN
                    if [ "${'$'}docker_absent" = yes ]; then reason=no-container-engine; else reason=the-suite-skipped-its-tests; fi
                  else
                    suite=RAN; reason=none
                  fi
                elif [ "${'$'}summary_status" -eq 0 ]; then
                  if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}1" = "0" ]; then
                    reason=suite-failed; verdict=1
                  elif [ "${'$'}4" = "${'$'}1" ]; then
                    suite=NOT_RUN; reason=the-suite-skipped-its-tests
                    if [ "${'$'}docker_absent" = yes ]; then reason=no-container-engine; fi
                  else
                    reason=no-xml-report; verdict=1
                  fi
                elif [ "${'$'}docker_absent" = yes ]; then
                  suite=NOT_RUN; reason=no-container-engine
                else
                  verdict=${'$'}summary_status
                  if [ -z "${'$'}summary_line" ]; then reason=no-summary-in-log; fi
                fi
                echo containers-maven-status=${'$'}maven_status containers-xml=${'$'}xml_present containers-xml-valid=${'$'}xml_valid containers-suite=${'$'}suite containers-reason=${'$'}reason
                if [ "${'$'}verdict" -ne 0 ]; then
                  echo "the suite of the containers failed" >&2
                  exit "${'$'}verdict"
                fi
            """.trimIndent())
        }
        stage("package") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" verify -Dtest="!MySqlIntegrationTests" -DfailIfNoTests=false
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom
                test -f target/site/jacoco/jacoco.xml
                test -f target/bom.json
                ls -l target/*.jar
            """.trimIndent())
        }
        stage("coverage") {
            sh("""
                set -eu
                report="${'$'}LAB_DIR/project/target/site/jacoco/jacoco.xml"
                line=$(grep -o '<counter type="LINE" missed="[0-9]*" covered="[0-9]*"/>' "${'$'}report" | tail -1)
                if [ -z "${'$'}line" ]; then
                  echo "the report of the coverage holds no line" >&2
                  exit 1
                fi
                missed=$(echo "${'$'}line" | sed -E 's/.*missed="([0-9]+)".*/\1/')
                covered=$(echo "${'$'}line" | sed -E 's/.*covered="([0-9]+)".*/\1/')
                total=${'$'}(( missed + covered ))
                if [ "${'$'}total" = "0" ]; then
                  echo "the report of the coverage holds no line" >&2
                  exit 1
                fi
                percent=${'$'}((( covered * 100 ) / total ))
                echo coverage=${'$'}percent threshold=${'$'}COVERAGE_MIN
                if [ "${'$'}percent" -lt "${'$'}COVERAGE_MIN" ]; then
                  echo "the coverage is under the floor the template declares" >&2
                  exit 1
                fi
            """.trimIndent())
        }
        stage("artifacts") {
            sh("""
                set -eu
                mkdir -p artifacts
                cp "${'$'}LAB_DIR/project/target/site/jacoco/jacoco.xml" artifacts/jacoco.xml
                cp "${'$'}LAB_DIR/project/target/bom.json" artifacts/bom.json
                for suite in unit integration containers; do
                  mkdir -p "artifacts/surefire-reports/${'$'}suite"
                  # A suite that wrote no XML (containers without an engine) copies
                  # nothing here instead of failing on the unmatched glob.
                  for report in "${'$'}LAB_DIR/reports/${'$'}suite/"*.xml; do
                    [ -f "${'$'}report" ] && cp "${'$'}report" "artifacts/surefire-reports/${'$'}suite/"
                  done
                done
                echo artifact-jacoco=${'$'}(sha256sum artifacts/jacoco.xml | cut -d' ' -f1)
                echo artifact-sbom=${'$'}(sha256sum artifacts/bom.json | cut -d' ' -f1)
            """.trimIndent())
            archiveArtifacts("artifacts/**")
        }
        stage("publish") {
            sh("""
                set -eu
                publish="${'$'}LAB_DIR/publish"
                rm -rf "${'$'}publish"
                mkdir -p "${'$'}publish/app"
                cp "${'$'}LAB_DIR/project/target/"*.jar "${'$'}publish/app/app.jar"
                tar -cf "${'$'}publish/layer.tar" -C "${'$'}publish" app
                crane append --insecure -b "${'$'}BASE_IMAGE" -f "${'$'}publish/layer.tar" -t "${'$'}IMAGE_REGISTRY/${'$'}IMAGE_REPOSITORY:${'$'}IMAGE_TAG"
                echo published-digest=${'$'}(crane digest --insecure "${'$'}IMAGE_REGISTRY/${'$'}IMAGE_REPOSITORY:${'$'}IMAGE_TAG")
            """.trimIndent())
        }
        stage("manifests") {
            sh("""
                set -eu
                DIGEST=${'$'}(crane digest --insecure "${'$'}IMAGE_REGISTRY/${'$'}IMAGE_REPOSITORY:${'$'}IMAGE_TAG")
                cat > "${'$'}LAB_DIR/deployment.json" <<MANIFEST
                {
                  "apiVersion": "apps/v1",
                  "kind": "Deployment",
                  "metadata": {
                    "name": "staging",
                    "namespace": "${'$'}STAGING_NAMESPACE"
                  },
                  "spec": {
                    "replicas": 1,
                    "selector": {
                      "matchLabels": {
                        "app": "staging"
                      }
                    },
                    "template": {
                      "metadata": {
                        "labels": {
                          "app": "staging"
                        }
                      },
                      "spec": {
                        "automountServiceAccountToken": false,
                        "securityContext": {
                          "runAsNonRoot": true,
                          "runAsUser": 10001,
                          "runAsGroup": 10001,
                          "seccompProfile": {
                            "type": "RuntimeDefault"
                          }
                        },
                        "containers": [
                          {
                            "name": "staging",
                            "image": "${'$'}IMAGE_PULL_REGISTRY/${'$'}IMAGE_REPOSITORY@${'$'}DIGEST",
                            "command": ["/opt/java/openjdk/bin/java", "-XX:MaxRAMPercentage=60.0", "-jar", "/app/app.jar"],
                            "ports": [
                              {
                                "containerPort": 8080
                              }
                            ],
                            "resources": {
                              "requests": {
                                "memory": "384Mi"
                              },
                              "limits": {
                                "memory": "768Mi"
                              }
                            },
                            "securityContext": {
                              "allowPrivilegeEscalation": false,
                              "readOnlyRootFilesystem": true,
                              "capabilities": {
                                "drop": ["ALL"]
                              }
                            },
                            "volumeMounts": [
                              {
                                "name": "tmp",
                                "mountPath": "/tmp"
                              }
                            ]
                          }
                        ],
                        "volumes": [
                          {
                            "name": "tmp",
                            "emptyDir": {}
                          }
                        ]
                      }
                    }
                  }
                }
                MANIFEST
                cat > "${'$'}LAB_DIR/service.json" <<MANIFEST
                {
                  "apiVersion": "v1",
                  "kind": "Service",
                  "metadata": {
                    "name": "staging",
                    "namespace": "${'$'}STAGING_NAMESPACE"
                  },
                  "spec": {
                    "selector": {
                      "app": "staging"
                    },
                    "ports": [
                      {
                        "port": 8080,
                        "targetPort": 8080
                      }
                    ]
                  }
                }
                MANIFEST
            """.trimIndent())
        }
        stage("deliver") {
            withCredentials(dev.rubentxu.pipeline.v2.dsl.StepSpec.CredentialsBinding.file("staging-kubeconfig", "STAGING_KUBECONFIG")) {
                sh("set -eu; export KUBECONFIG=\$STAGING_KUBECONFIG; kubectl apply -f \"\$LAB_DIR/deployment.json\" -f \"\$LAB_DIR/service.json\"; kubectl rollout status deployment/staging --timeout=300s")
                sh("set -eu; export KUBECONFIG=\$STAGING_KUBECONFIG; echo ran-image=$(kubectl get pod -l app=staging -o jsonpath='{.items[0].status.containerStatuses[0].imageID}')")
                sh("set -eu; echo health=$(wget -qO- \"http://\$STAGING_SERVICE.\$STAGING_NAMESPACE.svc.cluster.local:\$STAGING_PORT/actuator/health\")")
                sh("set -eu; echo vets=$(wget -qO- \"http://\$STAGING_SERVICE.\$STAGING_NAMESPACE.svc.cluster.local:\$STAGING_PORT/vets\")")
                sh("set -eu; export KUBECONFIG=\$STAGING_KUBECONFIG; kubectl delete deployment staging --ignore-not-found --wait=true; kubectl delete service staging --ignore-not-found")
            }
        }
    }
}
