plugins {
    kotlin("jvm")
    // Selective mutation (the rules of the configuration of a run). Run
    // explicitly::pipeline-runtime:pitest
    id("info.solidsoft.pitest")
}

pitest {
    junit5PluginVersion = "1.2.1"
    // The capture adapter is the third seam of this module: its capture
    // law is that the bytes an emitted receipt names stay retrievable and
    // untouched — the digest-addressed write-once securing, the visible
    // copy and the read-back that mints the receipt are the decisions that
    // hold it, and a lane that mutated one of them would leave the others
    // unmeasured.
    //
    // The type that HOLDS the rules, and the companion that APPLIES them:
    // the two halves of the same subject, and a lane that mutated one of
    // them would leave the other unmeasured.
    //
    // The step that READS a parameter of the run is the second seam of this
    // module, and it is named for the same reason: its handler decides between
    // the value the run carries and the refusal that NAMES a parameter the run
    // does not declare, and its two codecs are the wire both answers travel
    // on. A lane that mutated the handler and left the codecs unmeasured would
    // leave the wire unguarded, and the other way round.
    //
    // The `schema` of each codec used to be a value nobody read: the
    // `StepCodec` interface gave it as a default, no codec of the core
    // overrode it, and the catalogue published it empty — the text that says
    // "nobody declared the arguments of this step" and nothing more.
    //
    // It is DECLARED now: every codec of the core declares the arguments it
    // accepts, and the catalogue publishes that declaration. The row that
    // compares the declaration with the payload the codec really encodes runs
    // in this lane, so a mutant of the declaration is a RED lane and not a
    // survivor that nobody read.
    //
    // The receipt and the identity vocabulary it carries are the fourth seam:
    // a receipt promises an identity for every capture — a minted capture id
    // independent of name, path and bytes, a digest identity for the bytes,
    // and a visible name that describes and never identifies — and the guard
    // clauses of those types ARE that promise. A lane that mutated the
    // vocabulary would let a name-shaped value pass as content identity, so
    // the vocabulary and the receipt are named targets with the tests that
    // refuse the wrong shapes.
    //
    // The JUnit publication is the fifth seam: its handler decides what a
    // publication declares about captured bytes, and the ORDER of capture and
    // parse is the law it lives by — every total it publishes is parsed from
    // the bytes read back against the receipt, so a workspace file rewritten
    // after the capture cannot change what was published, and a capture the
    // store cannot answer for is a refusal, never a summary. A lane that
    // mutated the handler would leave that order, those refusals and the wire
    // they travel on unmeasured.
    // The bounded copier is the contributing seam the archive adapter delegates its
    // charging loop to: it counts input bytes against the per-file and remaining-total
    // ceilings and digests exactly what it wrote, so a mutant of a boundary or of the
    // discard would leave the adapter's refusal law unmeasured.
    // Secure staging is the contributing seam the archive adapter delegates its
    // per-file entry decision to: it re-resolves the selected source inside the
    // workspace, charges the budget before retaining, seals only the bytes it
    // measured at the digest address and releases an occupied address when the
    // verified copy fails, so a mutant of a refusal boundary would seal a
    // substituted source unmeasured.
    // The receipt reader is the contributing seam the archive adapter delegates
    // its verified read-back to: it resolves the digest address from the
    // receipt, refuses a stale size or a foreign digest and delivers only the
    // bytes the one opening verified, so a mutant of a refusal boundary would
    // hand out bytes a receipt cannot vouch for, unmeasured.
    // The capture transaction is the contributing seam the archive adapter delegates
    // its commitment to: it commits a prepared batch as one unit or withdraws it
    // whole, mints the receipts of the committed entries and attaches what a
    // take-back left behind after the cause, so a mutant of that mapping would
    // publish half a batch or drop its residue unmeasured.
    // The archive result is the contributing seam the archive adapter delegates
    // its decision to: it turns a finished capture — committed receipts or a
    // refusal with its cleanup residue after the cause — into the event and
    // the result the caller performs, so a mutant of that mapping would
    // misclassify a refusal or let a cleanup failure replace the cause that
    // stopped the capture, unmeasured.
    targetClasses = listOf(
        "dev.rubentxu.pipeline.v2.runtime.ArchiveArtifactsOperationsAdapter*",
        "dev.rubentxu.pipeline.v2.runtime.BoundedCopier*",
        "dev.rubentxu.pipeline.v2.runtime.SecureStaging*",
        "dev.rubentxu.pipeline.v2.runtime.ReceiptReader*",
        "dev.rubentxu.pipeline.v2.runtime.CaptureTransaction*",
        "dev.rubentxu.pipeline.v2.runtime.ArchiveResult*",
        "dev.rubentxu.pipeline.v2.runtime.ArchiveResults*",
        "dev.rubentxu.pipeline.v2.runtime.CaptureReceipt",
        "dev.rubentxu.pipeline.v2.runtime.ArtifactId",
        "dev.rubentxu.pipeline.v2.runtime.ArtifactName",
        "dev.rubentxu.pipeline.v2.runtime.BlobId",
        "dev.rubentxu.pipeline.v2.runtime.CustodyReceipt",
        "dev.rubentxu.pipeline.v2.runtime.TransferTicket",
        "dev.rubentxu.pipeline.v2.runtime.CorePublishJUnitReportsStep*",
        "dev.rubentxu.pipeline.v2.runtime.RunConfiguration*",
        "dev.rubentxu.pipeline.v2.runtime.CoreParamStep*",
        "dev.rubentxu.pipeline.v2.runtime.ParamInput",
        "dev.rubentxu.pipeline.v2.runtime.ParamOutput*",
    )
    targetTests = listOf(
        "dev.rubentxu.pipeline.v2.runtime.ArchiveArtifactsOperationsAdapterTest",
        "dev.rubentxu.pipeline.v2.runtime.BoundedCopierTest",
        "dev.rubentxu.pipeline.v2.runtime.SecureStagingTest",
        "dev.rubentxu.pipeline.v2.runtime.ReceiptReaderTest",
        "dev.rubentxu.pipeline.v2.runtime.CaptureTransactionTest",
        "dev.rubentxu.pipeline.v2.runtime.ArchiveResultTest",
        "dev.rubentxu.pipeline.v2.runtime.CaptureReceiptIdentityTest",
        "dev.rubentxu.pipeline.v2.runtime.CorePublishJUnitReportsStepTest",
        "dev.rubentxu.pipeline.v2.runtime.RunConfigurationTest",
        "dev.rubentxu.pipeline.v2.runtime.CoreParamStepTest",
        "dev.rubentxu.pipeline.v2.runtime.CoreStepInputSchemaTest",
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
    // `api(:pipeline-runtime-api)`, not `implementation`: the three production
    // adapters (`RuntimeRecoverPortStoreAdapter`, `RuntimeControlPortStoreAdapter`,
    // `RuntimeIntrospectionPortStoreAdapter`) implement the port interfaces
    // declared in the new module and reference their sealed ADTs in their public
    // type signatures. `api` makes the contract transitive: a downstream module
    // that depends on `:pipeline-runtime` keeps seeing the ports without an extra
    // `implementation(:pipeline-runtime-api)` declaration. `implementation` would
    // break compile against the four ports for any importer that did not also
    // depend on the API module directly.
    api(project(":pipeline-runtime-api"))
    // `api`, not `implementation`: the adapter composition reaches `OutputStreamId`,
    // `OutputTailState`, `EventRecordReadPort`, and the event-plane read cursors
    // (the introspect adapter's `EventQuery.All` argument and the recover adapter's
    // `ReplayCursor.load`). Hiding any of these behind `implementation` would put
    // them at `runtime` scope in the POM and hand a consumer a contract whose own
    // value types it cannot resolve at compile time — exactly the failure mode the
    // Read-side wires guard against
    // After the split, these two `api` deps are technically
    // reachable transitively from `:pipeline-runtime-api`. They are kept as direct
    // `api` declarations for the (legitimate) `:pipeline-events` / `:pipeline-output`
    // consumption that the adapters do, NOT because the new module forces it: a
    // future tightening that drops them here in favour of a single
    // `api(:pipeline-runtime-api)` would still leave the contracts transitive.
    api(project(":pipeline-events"))
    api(project(":pipeline-output"))
    // `testImplementation`, not `implementation`: this module's PRODUCTION code no longer
    // names any store. Its adapters hold the PORTS — the journal, the cursor, the lease —
    // and those ports live in `:pipeline-runtime-api`, which is declared above as `api`.
    // What is left of `:pipeline-events-store` here is the in-memory implementation of the
    // journal and the cursor, and it is there for the unit tests, which need a store that
    // answers without a database. The edge is a TEST edge: the production classpath of this
    // module reaches the ports and the adapters, and nothing else.
    testImplementation(project(":pipeline-events-store"))
    implementation(project(":pipeline-output-store"))
    implementation(libs.kotlin.stdlib)

    // The engine's own dependencies, after the move out of `:pipeline-application`.
    //
    // The engine was a package of the CLI module and it borrowed that module's
    // classpath. Now that it IS a module, it declares what it uses, and the
    // arrow runs one way: the CLI depends on the engine, never the reverse.
    //
    // `:pipeline-step-sdk` is not one dependency but four: the engine reaches
    // the step contract (`:api`), the durable shell and replay policies
    // (`:runtime`), the file executors (`:files`) and the git transcript
    // (`:scm-git`). Each is declared for the symbols it actually carries.
    implementation(project(":pipeline-step-sdk:api"))
    implementation(project(":pipeline-step-sdk:runtime"))
    implementation(project(":pipeline-step-sdk:files"))
    implementation(project(":pipeline-step-sdk:scm-git"))
    // `core.junit.publishReports` verifies reports through the certified JUnit parser the
    // junit module owns; the runtime consumes that reading rather than redefining it.
    implementation(project(":pipeline-step-sdk:junit"))
    // The credential scope the engine admits and leases.
    implementation(project(":pipeline-credentials-api"))
    // `api`, not `implementation`: [CredentialScopeFailure.SecretNotMaskable] is part of this
    // module's PUBLIC type signature and it names the executor's [UnmaskableSecret], the value
    // that says WHICH credential cannot be masked and how short it is. With `implementation` an
    // importer that did not also declare `:pipeline-credentials-executor` would hold a contract
    // whose own value types it cannot resolve at compile time — the same failure mode the
    // `api` declarations above exist to prevent. The executor module publishes no contract of
    // its own, so this edge widens the compile classpath without publishing anything new.
    api(project(":pipeline-credentials-executor"))
    // The scripting contract the scripted frontend and the DSL steps speak.
    implementation(project(":pipeline-scripting-api"))
    // The local artifact index the engine reads and writes.
    implementation(project(":pipeline-artefacts-local"))
    // The tooling implementation behind the tool scopes: the shared reader of
    // installed releases and the catalogue-driven installer. `implementation`,
    // not `api`: no public signature of this module names a tooling type, so a
    // consumer of the engine compiles against the domain tool contract alone.
    implementation(project(":pipeline-tooling"))
    // The coroutines the engine's parallel stage and file-lock coordination use.
    implementation(libs.kotlinx.coroutines.core)
    // The telemetry the engine's spans and metrics are written with. The
    // OTLP EXPORTERS stay in `:pipeline-application`: the engine produces
    // telemetry, and what is DONE with it is the CLI's decision.
    implementation(platform(libs.opentelemetry.bom))
    implementation(libs.opentelemetry.api)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.sdk.autoconfigure)
    // The JSON the engine's wire codecs and event payloads speak.
    implementation(libs.kotlinx.serialization.json)

    // Unit-test wiring, because `src/test/kotlin` is not empty.
    //
    // The module carries THREE unit tests, and each one is there for ONE
    // subject:
    //
    //  - `RunCancellationDecisionTest` — the cancellation rule. It is a pure
    //    function over four observed facts (who owns the run, whether the run
    //    is known, whether it already finished, whether a cancel was already
    //    recorded), and it decides whether a cancel may proceed. That rule
    //    used to live buried inside a store-backed adapter, where nothing
    //    could reach it: the adapter's own "is this run terminal?" check
    //    turned out to read the wrong fact (the first TERMINAL OPERATION row,
    //    which a half-finished run has as soon as its first step succeeds),
    //    and no test could have said so.
    //  - `RuntimeIntrospectionPortStoreAdapterTest` — what the introspection
    //    plane may say about a RUN. The run's terminal fact is the event
    //    lane's `RunFinished` bookend, not a journal row about one operation.
    //  - `RuntimeRecoverPortStoreAdapterTest` — what the recover plane may
    //    close, and how. The run's verdict is the verdict of ALL of its work,
    //    computed by the domain's single reducer, and it is `null` while the
    //    run still has work in flight.
    //
    // The store-backed half of this module is NOT unit-tested, and does not
    // pretend to be: an adapter that reads a lease, writes a journal and
    // appends an event needs a real lease, a real journal and a real event
    // store, which is what the integration lane composes. A JUnit class that
    // faked the modules under test would be a harness, and harnesses are not
    // what this repository buys.
    //
    // What turns a missing observer into a failure lives outside Gradle:
    // `scripts/verify-all.sh` enumerates the modules it asks from the
    // filesystem and fails when a module that has a test source produces no
    // JUnit XML. The wiring that could have produced the misleading green is
    // gone from the modules that have no tests, so no module reaches that
    // check in silence.
    testImplementation(libs.junit.jupiter)
    // The metric reader the observability rows read. It is a TEST instrument:
    // it collects what the SDK would have exported, so a row can assert on
    // the measurement instead of on the code that produced it.
    testImplementation(libs.opentelemetry.sdk.testing)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// NOT published, and the absence of `maven-publish` is the mechanism.
//
// The four ports live in `:pipeline-runtime-api`, which is the published
// contract: it is in `publishedContractModules`, in the BOM and in the
// release candidate manifest. This module holds the three adapters that
// implement those ports over the event store, the journal and the lease,
// and it is consumed only by `:pipeline-application`, at `implementation`
// scope. An external consumer compiles against the ports and never against
// the adapters, so an artifact for them would resolve nothing and would
// carry a POM naming `:pipeline-events-store` and `:pipeline-output-store`.
//
// A `publishing { }` block used to sit here, declaring an `sdk` publication
// that no task depended on: `publishedContractModules` does not name this
// module and the root `publishSdkForExternalPlugin` task never reached it.
// It was the fossil of the alternative this module was not built for —
// published as a contract — and it left two ways to read the module's fate
// when there is only one. The sibling modules that are not published
// (`:pipeline-events-store`, `:pipeline-output-store`) carry no
// `maven-publish` either, and this one now follows the same rule.

// Unit-test wiring, because `src/test/kotlin` is not empty.
// The subjects of those tests, and why the store-backed half of this module is
// left to the integration lane, are stated with the dependencies it belongs to.
tasks.test {
    useJUnitPlatform()

    // The published ABI dumps are an INPUT of this task, and not files a test
    // happens to read. A test that reads a file Gradle does not know about is
    // not re-run when that file changes: the task is UP TO DATE, the green is
    // a cache, and the rule the test exists to enforce is never applied to the
    // tree it guards. The dumps are the ABI a consumer compiles against, and
    // the rule that no published ABI names an OpenTelemetry Java type reads
    // them.
    inputs.files(
        fileTree(rootProject.projectDir) {
            include("**/*.api")
            exclude("**/build/**")
        },
    )
}
