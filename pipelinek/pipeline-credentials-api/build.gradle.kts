plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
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
    // No explicit kotlin-stdlib declaration: the Kotlin JVM plugin already
    // contributes it as an `api` dependency. Declaring it here as
    // `implementation` overrode that to `runtime` scope in the POM, the same
    // trap `:pipeline-events` documents.
    // `api`, not `implementation`, for the two contracts whose types this
    // module's public signatures name: the domain (`Credential`,
    // `SecretHandle`, `CredentialsId`) and the event plane (`DomainEvent`,
    // `EventSink`). A consumer that names those types compiles against both
    // contracts, so both belong on its compile classpath.
    api(project(":pipeline-domain"))
    api(project(":pipeline-events"))
    implementation(project(":pipeline-scripting-api"))

    testImplementation(libs.kotlin.reflect)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

// This module is on `publishedContractModules` in `pipelinek/build.gradle.kts`:
// the credentials contract resolves as a Maven coordinate from the same
// build-local repository as the other contracts, at the version the root
// project declares. The pattern mirrors `:pipeline-events` exactly.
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

// This module has NO performance lane. A lane over `sourceSets["test"]` would be a green
// performance gate that measured nothing: Gradle 8.14 has no `failOnNoDiscoveredTests`
// property, so a source set with no tagged test reports success regardless. (The property
// arrives in Gradle 9, and this build runs on 8.14.5.)
// `StreamingRedactor`'s throughput floor is therefore not enforced by a timed probe: a
// wall-clock floor is a property of the machine, not of the code. What the unit tests
// enforce is the BEHAVIOUR the floor was standing in for: the redactor masks the secret
// it was given and does not mask what is not a secret.

