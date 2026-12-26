// GENERATED-DIVERGENTE from pipelinek-fabric-examples/pipelines/petclinic-maven.pipeline.kts at 05b7237 — do not edit the body by hand; regenerate with tools/petclinic-source.py sync (body pinned divergente in tools/petclinic-source.pin.json)

// Minimum engine: PipelineK 0.110.0 or later (required/range/paramValue, publishJUnitReports with failOnFailure, and verifyCoverage); 0.109.0 rejects this script at compile time.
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

    // The value of a declared parameter: the one the run carries, or the one the deployment left.
    fun parameterText(value: ParameterValue, fallback: String?): String? = when (value) {
        is ParameterValue.Text -> value.value
        is ParameterValue.Choice -> value.value
        is ParameterValue.Flag -> value.value.toString()
        ParameterValue.Absent -> fallback
        ParameterValue.Inactive -> null
    }

    // Decides a required suite after the native JUnit publication has captured and judged its XML.
    fun requiredVerdictScript(suite: String): String = """
        set -eu
        . "${'$'}LAB_DIR/env.sh"
        verdict_file="${'$'}LAB_DIR/verdicts/$suite.status"
        if [ ! -f "${'$'}verdict_file" ]; then
          echo "$suite-verdict=FAILED reason=missing-maven-status" >&2
          exit 1
        fi
        suite_status=""
        xml_present=""
        copy_failed=""
        extra=""
        read -r suite_status xml_present copy_failed extra < "${'$'}verdict_file" || true
        case "${'$'}suite_status" in
          ''|*[!0-9]*)
            echo "$suite-verdict=FAILED reason=invalid-verdict-state $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present $suite-copy-failed=${'$'}copy_failed" >&2
            exit 1
            ;;
        esac
        case "${'$'}copy_failed" in
          0|1) ;;
          *)
            echo "$suite-verdict=FAILED reason=invalid-verdict-state $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present $suite-copy-failed=${'$'}copy_failed" >&2
            exit 1
            ;;
        esac
        if [ -n "${'$'}extra" ] || { [ "${'$'}xml_present" != "yes" ] && [ "${'$'}xml_present" != "no" ]; }; then
          echo "$suite-verdict=FAILED reason=invalid-verdict-state $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present $suite-copy-failed=${'$'}copy_failed" >&2
          exit 1
        fi
        if [ "${'$'}copy_failed" -ne 0 ]; then
          echo "$suite-verdict=FAILED reason=copy-failed $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present $suite-copy-failed=${'$'}copy_failed" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "yes" ] && [ "${'$'}suite_status" != "0" ]; then
          echo "$suite-verdict=FAILED reason=maven-exit-contradicts-xml $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}suite_status" != "0" ]; then
          echo "Maven failed. See the preceding output." >&2
          echo "$suite-verdict=FAILED reason=maven-failed-without-xml $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ]; then
          echo "$suite-verdict=FAILED reason=no-xml-report $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        echo "$suite-verdict=JUDGED_BY_XML reason=none $suite-maven-status=0 $suite-xml=yes"
    """.trimIndent()

    // Decides containers after the optional native publication so present XML is judged before any NOT_RUN.
    fun containersVerdictScript(): String = """
        set -eu
        . "${'$'}LAB_DIR/env.sh"
        verdict_file="${'$'}LAB_DIR/verdicts/containers.status"
        if [ ! -f "${'$'}verdict_file" ]; then
          echo "containers-verdict=FAILED reason=missing-verdict-state" >&2
          exit 1
        fi
        status=""
        xml_present=""
        copy_failed=""
        containers_engine=""
        extra=""
        read -r status xml_present copy_failed containers_engine extra < "${'$'}verdict_file" || true
        case "${'$'}status" in
          ''|*[!0-9]*)
            echo "containers-verdict=FAILED reason=invalid-verdict-state containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-copy-failed=${'$'}copy_failed containers-engine=${'$'}containers_engine" >&2
            exit 1
            ;;
        esac
        case "${'$'}copy_failed" in
          0|1) ;;
          *)
            echo "containers-verdict=FAILED reason=invalid-verdict-state containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-copy-failed=${'$'}copy_failed containers-engine=${'$'}containers_engine" >&2
            exit 1
            ;;
        esac
        if [ -n "${'$'}extra" ] || { [ "${'$'}xml_present" != "yes" ] && [ "${'$'}xml_present" != "no" ]; } || { [ "${'$'}containers_engine" != "present" ] && [ "${'$'}containers_engine" != "absent" ]; }; then
          echo "containers-verdict=FAILED reason=invalid-verdict-state containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-copy-failed=${'$'}copy_failed containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}copy_failed" -ne 0 ]; then
          echo "containers-verdict=FAILED reason=copy-failed containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-copy-failed=${'$'}copy_failed containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "yes" ] && [ "${'$'}status" != "0" ]; then
          echo "containers-verdict=FAILED reason=maven-exit-contradicts-xml containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}status" != "0" ]; then
          echo "Maven failed. See the preceding output." >&2
          echo "containers-verdict=FAILED reason=maven-failed-without-xml containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}containers_engine" = "present" ]; then
          echo "the containers suite wrote no surefire XML" >&2
          echo "containers-verdict=FAILED reason=no-xml-report containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}containers_engine" = "absent" ] && [ "${'$'}status" = "0" ]; then
          echo "containers=NOT_RUN reason=no-container-engine"
          echo "containers-verdict=NOT_RUN reason=no-container-engine containers-maven-status=0 containers-xml=no containers-engine=absent"
        else
          echo "containers-verdict=JUDGED_BY_XML reason=none containers-maven-status=0 containers-xml=yes containers-engine=${'$'}containers_engine"
        fi
    """.trimIndent()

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
                workspace="${'$'}PWD"
                cd "${'$'}LAB_DIR/project"
                # (0) Isolate this attempt before Maven runs. Surefire does not clear
                # target/surefire-reports between invocations, so an earlier suite's
                # TEST-*.xml would be staged below and counted as this suite's. Move
                # whatever an earlier suite or attempt left in the source or staged
                # directories — never delete it: it stays under stale-reports/.
                stale_reports="${'$'}LAB_DIR/stale-reports/unit"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}LAB_DIR/reports/unit" "${'$'}workspace/surefire-reports/unit"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}LAB_DIR/reports/unit" "${'$'}workspace/surefire-reports/unit"
                mkdir -p "${'$'}LAB_DIR/verdicts"
                rm -f "${'$'}LAB_DIR/verdicts/unit.status"
                # Run Maven in the open and stage every produced XML into both
                # LAB_DIR/reports/unit and workspace-relative surefire-reports/unit
                # before the native JUnit publication captures and judges it.
                suite_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="!*IntegrationTests" -DfailIfNoTests=false || suite_status=${'$'}?
                xml_present=no
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    xml_present=yes
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/unit/" || copy_failed=1
                    cp "${'$'}report" "${'$'}workspace/surefire-reports/unit/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                printf '%s %s %s\n' "${'$'}suite_status" "${'$'}xml_present" "${'$'}copy_failed" > "${'$'}LAB_DIR/verdicts/unit.status"
                echo unit-maven-status=${'$'}suite_status unit-xml=${'$'}xml_present unit-copy-failed=${'$'}copy_failed
            """.trimIndent())
            publishJUnitReports("surefire-reports/unit/TEST-*.xml", failOnFailure = true)
            sh(requiredVerdictScript("unit"))
        }
        stage("integration") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                workspace="${'$'}PWD"
                cd "${'$'}LAB_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the previous suite's surefire reports aside — never delete
                # them — so only this run's XML can be staged and published here.
                stale_reports="${'$'}LAB_DIR/stale-reports/integration"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}LAB_DIR/reports/integration" "${'$'}workspace/surefire-reports/integration"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}LAB_DIR/reports/integration" "${'$'}workspace/surefire-reports/integration"
                mkdir -p "${'$'}LAB_DIR/verdicts"
                rm -f "${'$'}LAB_DIR/verdicts/integration.status"
                # Record Maven status, XML presence, and copy health before the native
                # JUnit publication captures and judges this attempt's XML.
                suite_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="PetClinicIntegrationTests,CrashControllerIntegrationTests" -DfailIfNoTests=false || suite_status=${'$'}?
                xml_present=no
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    xml_present=yes
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/integration/" || copy_failed=1
                    cp "${'$'}report" "${'$'}workspace/surefire-reports/integration/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                printf '%s %s %s\n' "${'$'}suite_status" "${'$'}xml_present" "${'$'}copy_failed" > "${'$'}LAB_DIR/verdicts/integration.status"
                echo integration-maven-status=${'$'}suite_status integration-xml=${'$'}xml_present integration-copy-failed=${'$'}copy_failed
            """.trimIndent())
            publishJUnitReports("surefire-reports/integration/TEST-*.xml", failOnFailure = true)
            sh(requiredVerdictScript("integration"))
        }
        stage("containers") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                workspace="${'$'}PWD"
                cd "${'$'}LAB_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the earlier suites' surefire reports aside — never delete
                # them — so only this run's XML (possibly none, without a container
                # engine) can be staged and published here.
                stale_reports="${'$'}LAB_DIR/stale-reports/containers"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}LAB_DIR/reports/containers" "${'$'}workspace/surefire-reports/containers"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}LAB_DIR/reports/containers" "${'$'}workspace/surefire-reports/containers"
                mkdir -p "${'$'}LAB_DIR/verdicts"
                rm -f "${'$'}LAB_DIR/verdicts/containers.status"
                containers_engine=absent
                if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then containers_engine=present; fi
                if [ -n "${'$'}{DOCKER_HOST:-}" ]; then containers_engine=present; fi
                for socket in /var/run/docker.sock /run/docker.sock /run/podman/podman.sock; do
                  [ -S "${'$'}socket" ] && containers_engine=present
                done
                echo containers-engine=${'$'}containers_engine
                # Record facts only; never fail or declare NOT_RUN before the native
                # publication captures and judges any TEST-*.xml this attempt wrote.
                status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="MySqlIntegrationTests" -DfailIfNoTests=false || status=${'$'}?
                xml_present=no
                copy_failed=0
                for report in "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    xml_present=yes
                    cp "${'$'}report" "${'$'}LAB_DIR/reports/containers/" || copy_failed=1
                    cp "${'$'}report" "${'$'}workspace/surefire-reports/containers/" || copy_failed=1
                  fi
                done
                if [ "${'$'}copy_failed" -ne 0 ]; then
                  echo "JUnit copy failed" >&2
                fi
                printf '%s %s %s %s\n' "${'$'}status" "${'$'}xml_present" "${'$'}copy_failed" "${'$'}containers_engine" > "${'$'}LAB_DIR/verdicts/containers.status"
                echo containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-copy-failed=${'$'}copy_failed containers-engine=${'$'}containers_engine
            """.trimIndent())
            publishJUnitReports("surefire-reports/containers/TEST-*.xml", required = false, failOnFailure = true)
            sh(containersVerdictScript())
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
            val rawCoverageMin = parameterText(paramValue("COVERAGE_MIN"), env("COVERAGE_MIN"))
            val coverageMin = rawCoverageMin?.toIntOrNull()?.takeIf { it in 0..100 }
            if (coverageMin == null) {
                sh("""
                    set -eu
                    echo "refused: COVERAGE_MIN must be a whole percent between 0 and 100" >&2
                    exit 2
                """.trimIndent())
            } else {
                sh("""
                    set -eu
                    # verifyCoverage reads only a workspace-relative path, and LAB_DIR may be
                    # absolute or outside the workspace, so copy the report here byte-for-byte.
                    mkdir -p coverage-report
                    cp "${'$'}LAB_DIR/project/target/site/jacoco/jacoco.xml" coverage-report/jacoco.xml
                    echo coverage-report=coverage-report/jacoco.xml
                """.trimIndent())
                verifyCoverage(report = "coverage-report/jacoco.xml", minPercent = coverageMin)
            }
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
