plugins {
    kotlin("jvm")
    // The durable vocabulary carries `@Serializable` types (`ReplayCursor`), and the
    // serialization PLUGIN is what generates their serializers. The serialization
    // RUNTIME is already on this module's compile classpath and in its POM:
    // `:pipeline-domain` declares it as `api`, and this module depends on the domain
    // as `api`. Adding the plugin therefore changes no dependency and no published
    // coordinate — it only lets the types this module publishes stay the same types
    // they were.
    kotlin("plugin.serialization")
    `maven-publish`
    // Selective mutation (the rules of the configuration of a run). Run
    // explicitly::pipeline-runtime-api:pitest
    id("info.solidsoft.pitest")
}

pitest {
    junit5PluginVersion = "1.2.1"
    // The verifier of an incremental retained read is the seam of this module: it is
    // the one place that decides whether the bytes handed out are the bytes that were
    // digested, and whether the handle behind them is released when the read
    // succeeds, fails, or is abandoned before its end. A lane that mutated it would
    // leave every read-back of a capture and of a stash unmeasured, and the digest
    // the ports promise would be a promise without a witness.
    //
    // It is the ONLY seam named here, and not the stores around it, because the
    // stores decide WHICH refusal answers a request and the verifier decides WHETHER
    // the bytes that answer it are the bytes that were digested. The first is held
    // by the laws of the retained store, over real trees of files; the second is
    // held by no other row, and a mutation of it is invisible to them.
    //
    // TWO mutants of this seam SURVIVE, and they are recorded here instead of being
    // killed: the two boundaries of the guard that a read of no bytes takes. A read
    // of no bytes asks the source for no bytes and digests no bytes and counts no
    // bytes, and a source that honours the contract of a stream answers no bytes to
    // a request of no bytes, so the two branches of the guard agree and nothing the
    // rows can observe tells them apart.
    //
    // They are NOT excluded from the seam: a number that hides its survivors is a
    // number that cannot be read.
    targetClasses = listOf(
        "dev.rubentxu.pipeline.v2.runtime.capture.VerifiedRetainedInputStream*",
    )
    targetTests = listOf(
        "dev.rubentxu.pipeline.v2.runtime.capture.VerifiedRetainedInputStreamTest",
    )
    threads = System.getenv("PIT_THREADS")?.toInt() ?: 4
    timeoutConstInMillis = 10000
    outputFormats = listOf("XML", "HTML")
    mutators = listOf("DEFAULTS")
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
    // Module split precondition.
    // This module publishes (in a future cycle) the runtime ports
    // (RuntimeRecoverPort, RuntimeControlPort, RuntimeIntrospectionPort) and
    // their sealed ADTs / pure decider. The published artifact carries no
    // store-side type: a consumer that pulls `:pipeline-runtime-api` does NOT
    // transitively pull in JDBC, the file-backed lease, the SQLite event
    // store, or the segment output follower.
    // `api`, not `implementation`, and the distinction is the whole point.
    // `RecoverRefusal.PinnedBytesOutsideRecoveredRegion` carries `OutputPin`
    // and `OutputStreamId`; `RuntimeObservation.Running.outputTails` and
    // `OutputTailView.stream` carry `OutputStreamId` too. A consumer that
    // names these types then fails to compile if the dependency is hidden at
    // `implementation` scope — the same failure mode the read-side wires
    // guard against.
    api(project(":pipeline-domain"))
    api(project(":pipeline-output"))
    // No `api(:pipeline-events)` declaration is needed: no public type in this
    // module names an event-plane value. The host's `:pipeline-runtime` keeps
    // that wire because its adapters compose the event plane.
    // NO `:pipeline-events-store` and NO `:pipeline-output-store`: those are
    // internal implementations that MUST NOT leak into the SDK ABI. If a
    // future change needs them, the split has been done wrong.
    // No explicit kotlin-stdlib declaration: the Kotlin JVM plugin already
    // contributes it as an `api` dependency, and the sibling `:pipeline-output`
    // relies on exactly that. Declaring stdlib here as `implementation` would
    // override it to `runtime` scope in the POM — the same trap the
    // `:pipeline-events` build script calls out below.
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    // Required, not optional. Without it Gradle defaults to the JUnit 4 runner,
    // discovers zero JUnit 5 tests, and reports BUILD SUCCESSFUL with an empty
    // result set — a green gate that ran nothing. Mirrors the guard in
    // `:pipeline-runtime`.
    useJUnitPlatform()

    // The version catalog is an INPUT of this task, and not a file the test
    // happens to read. A test that reads a file Gradle does not know about is
    // not re-run when that file changes: the task is UP TO DATE, the green is
    // a cache, and the comparison the test exists to make is never made. The
    // catalog declares the version of the OpenTelemetry BOM that the published
    // compatibility contract names, so moving the version in the catalog has
    // to move the task too.
    inputs.files(rootProject.file("gradle/libs.versions.toml"))
}

// This module is now on `publishedContractModules` in
// `pipelinek/build.gradle.kts`. The `maven-publish` block makes that claim real by
// emitting an SDK Maven coordinate into `pipelinek/build/sdk-repo/`. The pattern
// mirrors `:pipeline-events` exactly; the version is not declared here
// (rootProject.version is the single authority; per-module `version =` is a
// release-time defect).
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