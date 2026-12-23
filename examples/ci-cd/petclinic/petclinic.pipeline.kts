// GENERATED-DIVERGENTE from pipelinek-fabric-examples/pipelines/petclinic-maven.pipeline.kts at 79623b1 — do not edit the body by hand; regenerate with tools/petclinic-source.py sync (body pinned divergente in tools/petclinic-source.pin.json)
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
                # Capture the Maven status instead of letting the error exit
                # kill the stage at this line: the reports of a red attempt
                # are the evidence of the failure, so whatever XML this
                # attempt produced is copied below BEFORE the exit code is
                # propagated. Maven runs in the open: its output is the
                # console's, and the verdict is read from the XML below.
                maven_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="!*IntegrationTests" -DfailIfNoTests=false || maven_status=${'$'}?
                # The verdict is read from the XML by structure (python3), never from the log.
                xml_present=no
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  [ -f "${'$'}report" ] && xml_present=yes
                done
                xml_counts=$(python3 - "${'$'}LAB_DIR/project/target/surefire-reports" <<'PY'
                import glob, os, sys
                from xml.etree import ElementTree as ET
                totals = [0, 0, 0, 0]
                for path in sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml'))):
                  try:
                    root = ET.parse(path).getroot()
                    if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                      raise ValueError('root is not testsuite: ' + root.tag)
                    counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                  except Exception as exc:
                    print('unparseable surefire report ' + path + ': ' + str(exc), file=sys.stderr)
                    sys.exit(1)
                  for i, count in enumerate(counts):
                    totals[i] += count
                print(*totals)
                PY
                ) || xml_counts=invalid
                if [ "${'$'}xml_counts" != "invalid" ] && [ "${'$'}xml_present" = "yes" ]; then
                  set -- ${'$'}xml_counts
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
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  exit 1
                fi
                if [ "${'$'}xml_counts" = "invalid" ]; then
                  echo "the unit suite report is not readable XML" >&2
                  exit 1
                fi
                if [ "${'$'}xml_present" = "no" ]; then
                  echo "the unit suite wrote no surefire XML" >&2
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
                # Capture the Maven status and copy this attempt's XML before
                # propagating any exit code, as in the unit suite.
                maven_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="PetClinicIntegrationTests,CrashControllerIntegrationTests" -DfailIfNoTests=false || maven_status=${'$'}?
                # The verdict is read from the XML by structure (python3), never from the log.
                xml_present=no
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  [ -f "${'$'}report" ] && xml_present=yes
                done
                xml_counts=$(python3 - "${'$'}LAB_DIR/project/target/surefire-reports" <<'PY'
                import glob, os, sys
                from xml.etree import ElementTree as ET
                totals = [0, 0, 0, 0]
                for path in sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml'))):
                  try:
                    root = ET.parse(path).getroot()
                    if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                      raise ValueError('root is not testsuite: ' + root.tag)
                    counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                  except Exception as exc:
                    print('unparseable surefire report ' + path + ': ' + str(exc), file=sys.stderr)
                    sys.exit(1)
                  for i, count in enumerate(counts):
                    totals[i] += count
                print(*totals)
                PY
                ) || xml_counts=invalid
                if [ "${'$'}xml_counts" != "invalid" ] && [ "${'$'}xml_present" = "yes" ]; then
                  set -- ${'$'}xml_counts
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
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  exit 1
                fi
                if [ "${'$'}xml_counts" = "invalid" ]; then
                  echo "the integration suite report is not readable XML" >&2
                  exit 1
                fi
                if [ "${'$'}xml_present" = "no" ]; then
                  echo "the integration suite wrote no surefire XML" >&2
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
                containers_engine=absent
                if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then containers_engine=present; fi
                if [ -n "${'$'}{DOCKER_HOST:-}" ]; then containers_engine=present; fi
                for socket in /var/run/docker.sock /run/docker.sock /run/podman/podman.sock; do
                  [ -S "${'$'}socket" ] && containers_engine=present
                done
                echo containers-engine=${'$'}containers_engine
                # Capture the Maven status and copy this attempt's XML before
                # propagating any exit code or verdict, as in the unit
                # suite. An attempt that produced no XML — this suite
                # without a container engine — copies nothing here and is
                # told apart below from a copy that could not be made.
                maven_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="MySqlIntegrationTests" -DfailIfNoTests=false || maven_status=${'$'}?
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/containers/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                # (3) The verdict is read from the XML by structure (python3); the engine absence is probed above, not grepped from a log.
                # A non-zero exit or a red XML always fails; only a green exit with every test skipped (or no XML) and no engine is NOT_RUN.
                xml_present=no
                for report in "${'$'}LAB_DIR/reports/containers"/TEST-*.xml; do
                  [ -f "${'$'}report" ] && xml_present=yes
                done
                xml_counts=$(python3 - "${'$'}LAB_DIR/reports/containers" <<'PY'
                import glob, os, sys
                from xml.etree import ElementTree as ET
                totals = [0, 0, 0, 0]
                for path in sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml'))):
                  try:
                    root = ET.parse(path).getroot()
                    if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                      raise ValueError('root is not testsuite: ' + root.tag)
                    counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                  except Exception as exc:
                    print('unparseable surefire report ' + path + ': ' + str(exc), file=sys.stderr)
                    sys.exit(1)
                  for i, count in enumerate(counts):
                    totals[i] += count
                print(*totals)
                PY
                ) || xml_counts=invalid
                xml_valid=yes
                if [ "${'$'}xml_counts" = "invalid" ]; then xml_valid=no; fi
                xml_tests=0; xml_failures=0; xml_errors=0; xml_skipped=0
                if [ "${'$'}xml_valid" = "yes" ]; then
                  set -- ${'$'}xml_counts
                  xml_tests=${'$'}1; xml_failures=${'$'}2; xml_errors=${'$'}3; xml_skipped=${'$'}4
                fi
                suite=FAILED
                reason=no-xml-report
                verdict=0
                if [ "${'$'}maven_status" -ne 0 ]; then
                  reason=suite-failed
                  verdict=${'$'}maven_status
                elif [ "${'$'}copy_failed" -ne 0 ]; then
                  reason=copy-failed
                  verdict=1
                elif [ "${'$'}xml_valid" = "no" ]; then
                  reason=unparseable-xml-report
                  verdict=1
                elif [ "${'$'}xml_present" = "yes" ]; then
                  echo containers-tests=${'$'}xml_tests containers-failures=${'$'}xml_failures containers-errors=${'$'}xml_errors containers-skipped=${'$'}xml_skipped
                  if [ "${'$'}xml_failures" != "0" ] || [ "${'$'}xml_errors" != "0" ]; then
                    reason=suite-failed; verdict=1
                  elif [ "${'$'}xml_tests" = "0" ]; then
                    reason=no-tests-in-report; verdict=1
                  elif [ "${'$'}xml_skipped" = "${'$'}xml_tests" ]; then
                    suite=NOT_RUN
                    if [ "${'$'}containers_engine" = "absent" ]; then reason=no-container-engine; else reason=the-suite-skipped-its-tests; fi
                  else
                    suite=RAN; reason=none
                  fi
                elif [ "${'$'}containers_engine" = "absent" ]; then
                  suite=NOT_RUN; reason=no-container-engine
                else
                  reason=no-xml-report; verdict=1
                fi
                echo containers-maven-status=${'$'}maven_status containers-xml=${'$'}xml_present containers-xml-valid=${'$'}xml_valid containers-engine=${'$'}containers_engine containers-suite=${'$'}suite containers-reason=${'$'}reason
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
                # No second test pass: the suites already ran above; the report bound to prepare-package renders from their jacoco.exec.
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" package -DskipTests -DfailIfNoTests=false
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
                counts=$(python3 - "${'$'}report" <<'PY'
                import sys
                from xml.etree import ElementTree as ET
                root = ET.parse(sys.argv[1]).getroot()
                counters = [e for e in root.iter('counter') if e.attrib.get('type') == 'LINE']
                if not counters:
                  print('the report of the coverage holds no line', file=sys.stderr)
                  sys.exit(1)
                last = counters[-1]
                print(last.attrib.get('missed', '0') + ' ' + last.attrib.get('covered', '0'))
                PY
                )
                set -- ${'$'}counts
                missed=${'$'}1; covered=${'$'}2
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
