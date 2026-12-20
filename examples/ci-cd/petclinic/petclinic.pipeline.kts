// GENERATED-DIVERGENTE from pipelinek-fabric-examples/pipelines/petclinic-maven.pipeline.kts at 938f471 — do not edit the body by hand; regenerate with tools/petclinic-source.py sync (body pinned divergente in tools/petclinic-source.pin.json)
// A real Maven project is built, tested, published and raised in an ephemeral staging.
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
                log="$1"
                line=${'$'}(grep -E '^\[INFO\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+${'$'}' "${'$'}log" | tail -1)
                if [ -z "${'$'}line" ]; then
                  echo "the log says nothing about the tests" >&2
                  exit 1
                fi
                echo "${'$'}line" | sed -E 's/^\[INFO\] Tests run: ([0-9]+), Failures: ([0-9]+), Errors: ([0-9]+), Skipped: ([0-9]+)$/\1 \2 \3 \4/'
                HELPER
                chmod +x "${'$'}LAB_DIR/summary.sh"
            """.trimIndent())
        }
        stage("quality") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                if ! ./mvnw -B -Dmaven.repo.local="${'$'}LAB_DIR/m2" validate > "${'$'}LAB_DIR/quality.log" 2>&1; then
                  tail -40 "${'$'}LAB_DIR/quality.log"
                  exit 1
                fi
                echo quality=ok
            """.trimIndent())
        }
        stage("unit") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                if ! ./mvnw -B -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="!*IntegrationTests" -DfailIfNoTests=false > "${'$'}LAB_DIR/unit.log" 2>&1; then
                  tail -40 "${'$'}LAB_DIR/unit.log"
                  exit 1
                fi
                summary=$(sh "${'$'}LAB_DIR/summary.sh" "${'$'}LAB_DIR/unit.log")
                set -- ${'$'}summary
                echo unit-tests=${'$'}1 unit-failures=${'$'}2 unit-errors=${'$'}3 unit-skipped=${'$'}4
                if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ]; then
                  echo "the unit suite failed" >&2
                  exit 1
                fi
                if [ "${'$'}1" = "0" ]; then
                  echo "the unit suite ran no test at all" >&2
                  exit 1
                fi
                mkdir -p "${'$'}LAB_DIR/reports/unit"
                cp "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml "${'$'}LAB_DIR/reports/unit/"
            """.trimIndent())
        }
        stage("integration") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                if ! ./mvnw -B -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="PetClinicIntegrationTests,CrashControllerIntegrationTests" -DfailIfNoTests=false > "${'$'}LAB_DIR/integration.log" 2>&1; then
                  tail -40 "${'$'}LAB_DIR/integration.log"
                  exit 1
                fi
                summary=$(sh "${'$'}LAB_DIR/summary.sh" "${'$'}LAB_DIR/integration.log")
                set -- ${'$'}summary
                echo integration-tests=${'$'}1 integration-failures=${'$'}2 integration-errors=${'$'}3 integration-skipped=${'$'}4
                if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ]; then
                  echo "the integration suite failed" >&2
                  exit 1
                fi
                if [ "${'$'}1" = "0" ]; then
                  echo "the integration suite ran no test at all" >&2
                  exit 1
                fi
                mkdir -p "${'$'}LAB_DIR/reports/integration"
                cp "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml "${'$'}LAB_DIR/reports/integration/"
            """.trimIndent())
        }
        stage("containers") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                if ! ./mvnw -B -Dmaven.repo.local="${'$'}LAB_DIR/m2" test -Dtest="MySqlIntegrationTests" -DfailIfNoTests=false > "${'$'}LAB_DIR/containers.log" 2>&1; then
                  tail -40 "${'$'}LAB_DIR/containers.log"
                  exit 1
                fi
                summary=$(sh "${'$'}LAB_DIR/summary.sh" "${'$'}LAB_DIR/containers.log")
                set -- ${'$'}summary
                echo containers-tests=${'$'}1 containers-failures=${'$'}2 containers-errors=${'$'}3 containers-skipped=${'$'}4
                if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ]; then
                  echo "the suite of the containers failed" >&2
                  exit 1
                fi
                if [ "${'$'}4" = "${'$'}1" ] && [ "${'$'}1" != "0" ]; then
                  if grep -q "Could not find a valid Docker environment" "${'$'}LAB_DIR/containers.log"; then
                    reason=no-container-engine
                  else
                    reason=the-suite-skipped-its-tests
                  fi
                  echo containers-suite=NOT_RUN containers-reason=${'$'}reason
                else
                  echo containers-suite=RAN containers-reason=none
                fi
                mkdir -p "${'$'}LAB_DIR/reports/containers"
                cp "${'$'}LAB_DIR/project"/target/surefire-reports/TEST-*.xml "${'$'}LAB_DIR/reports/containers/"
            """.trimIndent())
        }
        stage("package") {
            sh("""
                set -eu
                . "${'$'}LAB_DIR/env.sh"
                cd "${'$'}LAB_DIR/project"
                if ! ./mvnw -B -Dmaven.repo.local="${'$'}LAB_DIR/m2" verify -Dtest="!MySqlIntegrationTests" -DfailIfNoTests=false > "${'$'}LAB_DIR/package.log" 2>&1; then
                  tail -40 "${'$'}LAB_DIR/package.log"
                  exit 1
                fi
                if ! ./mvnw -B -Dmaven.repo.local="${'$'}LAB_DIR/m2" org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom > "${'$'}LAB_DIR/sbom.log" 2>&1; then
                  tail -40 "${'$'}LAB_DIR/sbom.log"
                  exit 1
                fi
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
                  cp "${'$'}LAB_DIR/reports/${'$'}suite/"*.xml "artifacts/surefire-reports/${'$'}suite/"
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
