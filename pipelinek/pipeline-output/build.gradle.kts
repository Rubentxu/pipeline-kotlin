plugins {
    kotlin("jvm")
    `maven-publish`
}

group = "dev.rubentxu.pipeline.v2"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
    }
}

dependencies {
    // `api`: every published type here is a value class, data class or interface over stdlib
    // types, so `implementation` would put the stdlib at `runtime` scope in the POM and hand a
    // consumer a contract whose own types it cannot resolve at compile time.
    api(libs.kotlin.stdlib)
    // Deliberately NO dependency:pipeline-events. The independence of the output plane from
    // The event plane is the whole point of, so it is enforced by the module graph
    // rather than by a convention somebody can violate.
    // :pipeline-domain enters only as `implementation`, for the one hashing
    // primitive inside OutputDigest.sha256Of: no domain type appears in this
    // module's published types, so no event vocabulary reaches a consumer.
    implementation(project(":pipeline-domain"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    // Required, not optional. Without it Gradle defaults to the JUnit 4 runner, discovers zero
    // JUnit 5 tests, and reports BUILD SUCCESSFUL with an empty result set — a green gate that ran
    // nothing. This module's first build did exactly that.
    // There is NO performance lane here, and none in `:pipeline-output-store` either: a task
    // over a source set with no tagged test reports success having executed nothing — the exact
    // failure mode the `useJUnitPlatform` line above exists to prevent, one layer up.
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The published output contract. An external consumer (Fabric's console reader) resolves
// OutputStreamId, OutputCursor, OutputPage, OutputReadPort, OutputReadResult and OutputRefusal as
// ordinary Maven coordinates from THIS source revision.
// `:pipeline-output-store` is deliberately absent and deliberately has no `maven-publish` of its
// own: this artifact carries no writer, no recovery entry point and no filesystem authority, so
// nothing a consumer resolves here can become a second writer of the Output Plane.
publishing {
    publications {
        create<MavenPublication>("sdk") {
            from(components["java"])
        }
    }
    repositories {
        maven {
            name = "sdk"
            url = uri(rootProject.layout.buildDirectory.dir("sdk-repo"))
        }
    }
}
