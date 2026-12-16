plugins {
    kotlin("jvm")
    `maven-publish`
}

// The tooling implementation is published on purpose: the catalogue-driven
// installer and the reader of installed releases are the same code the local
// runner and an external worker run, and a second copy in the worker would
// verify differently. Publication is what makes one implementation true in
// both places. The module therefore depends on the domain contract only:
// every type it names in its public surface is a domain type, a JDK path or
// one declared here, so a consumer that resolves this coordinate pulls the
// domain contract and nothing from the engine.
//
// The one public entry is the versioned facade, ToolingInstaller: typed
// options in, the domain ToolProvider out, with the contract version and
// maturity declared in the descriptor every sealed jar carries. The
// installer and reader behind it are internal; a sealed worker that loads
// this jar reflectively still reaches them by the names and shapes it
// already knows, and refuses a jar whose declared contract version is not
// the one it speaks before anything of it is built.

group = "dev.rubentxu.pipeline.v2"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
    }
}

dependencies {
    // `api`, not `implementation`: the provider in this module is a
    // `ToolProvider` over domain types, and its constructor names catalogue,
    // limits and platform values. A consumer that builds the provider has to
    // compile against those types, so the domain contract is part of this
    // module's compile surface, exactly as the runtime ports module declares
    // its own domain edge.
    api(project(":pipeline-domain"))
    // The JSON the catalogue, the lock and the installed descriptors are read
    // with. Everything is read element by element, so no serializer is
    // generated for a type this module declares.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    // Required, not optional: without it the JUnit 4 runner discovers zero
    // JUnit 5 tests and reports SUCCESS over an empty result set.
    useJUnitPlatform()
}

// This module is on `publishedContractModules` in `pipelinek/build.gradle.kts`.
// The `maven-publish` block makes that claim real by emitting an SDK Maven
// coordinate into `pipelinek/build/sdk-repo/`, mirroring the other contracts.
// The version is not declared here: the root build is the single authority.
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
