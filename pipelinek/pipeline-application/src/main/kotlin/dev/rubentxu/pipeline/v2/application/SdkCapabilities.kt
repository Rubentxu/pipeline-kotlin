package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.capture.CAPTURED_CONTENT_READ_CAPABILITY_ID
import dev.rubentxu.pipeline.v2.runtime.capture.STASH_GENERATION_READ_CAPABILITY_ID
import dev.rubentxu.pipeline.v2.runtime.capture.STASH_IMPORT_CAPABILITY_ID
import dev.rubentxu.pipeline.v2.runtime.materialization.WORKSPACE_FILE_MATERIALIZER_CAPABILITY_ID

/**
 * The registry of SDK capabilities the current build advertises.
 *
 * It is the single place in the tree where an SDK capability id lives. The
 * list is exposed by the `pipeline capabilities` subcommand and is the
 * machine-verifiable surface a consumer queries before invoking a
 * capability-gated path.
 *
 * ## What the status tells a consumer
 *
 * - [CapabilityStatus.PUBLISHED] — the build delivers it and its shape is
 *   stable.
 * - [CapabilityStatus.EXPERIMENTAL] — the build delivers it and its shape
 *   may still change.
 * - [CapabilityStatus.DEPRECATED] — the id is announced, and this build does
 *   NOT deliver it. A consumer that finds one of these must not build on it.
 *
 * The distinction between "announced" and "delivered" is the whole point of
 * the table: an id that no command and no published seam can serve is a
 * promise the build cannot keep, and a catalogue that keeps it in the
 * EXPERIMENTAL column would make a consumer try a path that does not exist.
 *
 * ## The table, and where it came from
 *
 * The seventeen ids and their publication state. The first two were published
 * together; the three runtime verbs came with the next release; the output
 * trio with the one after; the runtime trio with the following two; the
 * step's verdict and the failure's stage, with this build. The two follow
 * vocabularies carry two ids each: the one this build delivers, and the one it
 * announces and does not.
 *
 * | Capability ID                 | Status     | First published |
 * |-------------------------------|------------|-----------------|
 * | `output.follow.v1`            | DEPRECATED | `v0.49.0-rc1`   |
 * | `output.follow.v2`            | PUBLISHED  | `v0.62.0`       |
 * | `events.follow.v1`            | DEPRECATED | `v0.49.0-rc1`   |
 * | `events.follow.v2`            | DEPRECATED | `v0.62.0`       |
 * | `events.follow.v3`            | PUBLISHED  | `v0.62.0`       |
 * | `runtime.inspect.v1`          | EXPERIMENTAL | `v0.50.0-rc1` |
 * | `runtime.cancel.v1`           | EXPERIMENTAL | `v0.50.0-rc1` |
 * | `runtime.recover.v1`          | EXPERIMENTAL | `v0.50.0-rc1` |
 * | `output.read.digested.v1`     | EXPERIMENTAL | `v0.51.0-rc1` |
 * | `output.pin.v1`               | EXPERIMENTAL | `v0.51.0-rc1` |
 * | `output.refusal.retention.v1` | EXPERIMENTAL | `v0.51.0-rc1` |
 * | `runtime.structure.v1`        | DEPRECATED | `v0.53.0-rc1`   |
 * | `runtime.operation.v1`        | DEPRECATED | `v0.53.0-rc1`   |
 * | `runtime.eventshape.v1`       | DEPRECATED | `v0.54.0-rc1`   |
 * | `runtime.eventshape.v2`       | DEPRECATED | `v0.62.0`       |
 * | `events.stepoutcome.v1`       | PUBLISHED  | `v0.62.0`       |
 * | `events.failurestage.v1`      | PUBLISHED  | `v0.62.0`       |
 * | `events.stepoperation.v1`     | PUBLISHED  | `v0.98.0`       |
 * | `artifact.capture.read.v1`    | EXPERIMENTAL | `v0.100.0`    |
 * | `workspace.file.materialize.v1` | EXPERIMENTAL | `v0.103.0`  |
 * | `stash.generation.read.v1`    | EXPERIMENTAL | `v0.103.0`    |
 * | `stash.import.v1`             | EXPERIMENTAL | `v0.103.0`    |
 * | `tools.provider.v1`           | EXPERIMENTAL | `v0.105.0`    |
 * | `tools.provider.withoutcredentials.v1` | EXPERIMENTAL | `v0.108.0` |
 * | `tools.provider.acquirebudget.v1` | EXPERIMENTAL | `v0.108.0` |
 *
 * The table used to live in a second file, inside the module that implements
 * the runtime ports, and that file claimed to be the canonical one. It was a
 * duplicate: the same ids with the same states and the same first
 * publication, a second list to keep in step, and not a single reader. The
 * catalogue that the product actually prints is the one above, so it is the
 * one that owns the truth.
 *
 * ## Why the refusal vocabularies changed their version
 * The previous version changed these vocabularies by GROWING them: a fact that used to be folded
 * into another one became a case of its own, so a consumer could tell it apart. This version
 * changes them by SHRINKING them, and the reason is the mirror image.
 *
 * A refusal vocabulary names the reasons a read can be refused. Every case in it must be a fact
 * the product can actually report, because a consumer writes a branch for each one: a branch for a
 * fact that cannot happen is a promise the consumer cannot keep, and it is paid for in every
 * switch the consumer writes over the whole life of the contract.
 *
 * Four cases in these two vocabularies could not happen, and the census is not a matter of
 * opinion:
 *
 * - `OutputRefusal.Corrupt` said "the bytes in this range are unparseable: a row exists but its
 *   payload does not back it". The output plane's payloads are the bytes a child process wrote;
 *   nothing parses them, so nothing can find them unparseable. The plane whose payloads ARE
 *   parsed is the event plane, and it already answers with its own vocabulary: a row that does
 *   not decode is reported as an undecodable record inside the page, not as a refusal.
 * - `OutputRefusal.RangeLostRetention` was the read-side twin of `RetentionGap`, with the same
 *   three fields and the same meaning. Two public cases for one fact is one case too many.
 * - `OutputRefusal.FollowCancelled` said the consumer closed the follow handle. Closing a handle
 *   is a lifecycle operation of the consumer's own, and the follow's contract says the close is
 *   idempotent; it is not a refusal of a read.
 * - `EventFollowRefusal.RetentionLost` said the run's retention had lost its beginning. The
 *   event store keeps every row it writes — it never deletes one — so a cursor is only ever
 *   behind the tail, never ahead of a beginning that no longer exists.
 *
 * So the two ids that named those shapes are announced and NOT delivered, and the ids this
 * build delivers are `output.follow.v2` and `events.follow.v3`. A consumer compiled against the
 * old ids matches that sealed type exhaustively, and a case it does not know is a crash at
 * runtime rather than a compile error; that is why the old ids cannot keep claiming to be
 * delivered.
 *
 * The event plane's vocabulary is published in
 * `dev.rubentxu.pipeline.v2.events.follow` and the output plane's in
 * `dev.rubentxu.pipeline.v2.output`; their frozen ABI is in the `api` directory of each module.
 *
 * ## Why the follow capability changed its version
 * The follow's refusal vocabulary grew: `EventFollowRefusal` now names the
 * cursor past the tail and the storage failure as facts of their own, instead
 * of folding both into "the run does not exist". A consumer compiled against
 * the old vocabulary matches that sealed type exhaustively, and a case it
 * does not know is a crash at runtime, not a compile error.
 *
 * So the old id cannot keep claiming to be delivered: `events.follow.v1` is
 * announced and NOT delivered, which is exactly what DEPRECATED means here,
 * and `events.follow.v2` is the id a consumer of this vocabulary negotiates.
 * The vocabulary itself is published in `dev.rubentxu.pipeline.v2.events.follow`
 * and its frozen ABI is in `pipeline-events/api/pipeline-events.api`.
 *
 * `firstPublished` names the product version that FIRST CARRIES the id in this
 * line: for an id that already shipped it is the released version it shipped
 * in, and for an id that first ships here it is the version this
 * build declares. The release that carries it is named by its own tag.
 *
 * ## Why the event shape changed its version, and why v2 is announced and not delivered
 * The typed shape's `outcome` field carried the step's **type**, under a name
 * that promised a result. The same field now carries the step's **verdict**,
 * and the type has a field of its own. A consumer compiled against the old
 * shape reads a different thing out of the same field — and nothing in the
 * field's type says so. So the old id cannot keep claiming to be delivered:
 * `runtime.eventshape.v1` is announced and NOT delivered, which is exactly what
 * DEPRECATED means here.
 *
 * `runtime.eventshape.v2` named the TYPED SHAPE itself: the per-event-type view
 * of the event lane, with its own read port and its own classes. That view is
 * gone. Its only composer was an internal adapter that took the read port as
 * an OPTIONAL parameter defaulting to null, and when the adapter stopped
 * carrying it, the whole plane went with it — no command, no script and no
 * example reached it. A consumer that negotiates v2 therefore finds nothing
 * this build serves, so v2 is announced and NOT delivered as well.
 *
 * The route for a consumer of the shape is the raw event lane, which is where
 * the two facts the shape promised have been all along: the verdict in
 * `StepFinished.outcome` and the step's type in `StepFinished.stepType`. The
 * step's verdict in the raw event lane has its own id, `events.stepoutcome.v1`,
 * because a consumer that reads the event lane has to be able to ask whether
 * this build publishes a verdict at all: a terminal event with no verdict is
 * what an older build wrote, and a consumer that cannot tell that apart from
 * "unknown" is guessing.
 *
 * ## Why the failure's stage has its own id
 *
 * The failure event carries the stage the failure belongs to, and a consumer of the event lane
 * has to be able to ask whether this build publishes it: a failure that names no stage is what
 * an older build wrote, and a consumer that cannot tell that apart from a failure whose producer
 * did not know the stage is guessing. Worse than guessing: a failure that says no stage and a
 * failure in the **first** stage are different facts, and a consumer that reads the absent stage
 * as stage 0 invents a stage nobody said the failure belonged to.
 *
 * So the stage travels in the failure event, and `events.failurestage.v1` is the id that names
 * that vocabulary. It is not a new verdict and not a second model of results: the failure already
 * carried the evidence, and what it could not say was **where** it happened.
 *
 * ## Why the step's operation has its own id
 *
 * A step that runs inside a `parallel` branch publishes the durable operation it runs as, and
 * `events.stepoperation.v1` is the id that names that fact. The indices do not identify such a
 * step: two branches of one stage run steps with the same stage index and the same step index,
 * so the only thing that told them apart was the step NAME — a slug, which is a text and not a
 * fact, because two branches named `a b` and `a-b` spell the same one. A consumer that wanted
 * the console of one branch's step had to rebuild the operation id out of that slug and out of
 * the private spelling of the id.
 *
 * The operation is ABSENT for a step outside a branch: there the run, the stage and the step
 * already name the step, and the rows a reader already has keep reading the same way. So the
 * absence is a fact of its own — "this step does not run in a branch" — and a consumer that has
 * to tell it apart from "this build publishes no operation at all" negotiates this id.
 *
 * ## Why the structure and operation ids are announced and not delivered
 *
 * The introspection port publishes three ways of asking about a run: `inspect`
 * (what state is this run in), `runStructure` (enumerate its stages, steps and
 * operations, paginated) and `inspectOperation` (one operation, one attempt).
 *
 * The build delivers the first one — `pipelinek inspect --state` composes it —
 * and it delivers the other two by NOT delivering them. The adapter has the
 * methods; nothing in the tree calls them: no command, no script, no example.
 * A consumer that finds `runtime.structure.v1` in this catalogue and compiles
 * against it has nothing to call, and the failure would arrive at runtime
 * instead of at the catalogue.
 *
 * So the two ids say the truth: announced, and NOT delivered. That is what
 * DEPRECATED means here — it does not mean "will be removed", it means "do
 * not build on this, this build does not serve it". The same rule moved
 * `runtime.cancel.v1` there and back when the cancel verb arrived, and it is
 * the reason `events.follow.v1` and `runtime.eventshape.v1` sit there too.
 *
 * ## Negotiation
 *
 * A consumer negotiates by the presence of these ids in the artifact's
 * metadata. The absence of a capability means the consumer has to fall back
 * or to refuse — never to assume.
 */
object SdkCapabilities {
    /** Every capability this build knows. */
    val ALL: List<CapabilityEntry> = listOf(
        CapabilityEntry(
            // Announced, and NOT delivered by this build. The output plane's refusal vocabulary
            // named three facts the product cannot report: a payload that is unparseable (nothing
            // parses the output plane's bytes), a second case for a retention gap that already had
            // one, and the close of a follow handle (a lifecycle operation of the consumer's own).
            // A consumer compiled against the old vocabulary matches that sealed type
            // exhaustively: a case it does not know is a crash at runtime. `output.follow.v2` is
            // the id this build delivers.
            id = "output.follow.v1",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.49.0-rc1",
        ),
        CapabilityEntry(
            id = "output.follow.v2",
            status = CapabilityStatus.PUBLISHED,
            firstPublished = "v0.62.0",
        ),
        CapabilityEntry(
            // Announced, and NOT delivered by this build. The follow's refusal vocabulary grew
            // (the cursor past the tail and the storage failure became facts of their own), and a
            // consumer compiled against the three-case vocabulary matches that sealed type
            // exhaustively: a case it does not know is a crash at runtime. `events.follow.v2` is
            // the id this build delivered at the time.
            id = "events.follow.v1",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.49.0-rc1",
        ),
        CapabilityEntry(
            // Announced, and NOT delivered by this build. This vocabulary named a case for a run
            // whose retention had lost its beginning, and the event store keeps every row it
            // writes: nothing can produce that fact. `events.follow.v3` is the id this build
            // delivers.
            id = "events.follow.v2",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.62.0",
        ),
        CapabilityEntry(
            id = "events.follow.v3",
            status = CapabilityStatus.PUBLISHED,
            firstPublished = "v0.62.0",
        ),
        CapabilityEntry(
            // Delivered, and delivered through a published seam: `pipelinek inspect
            // --state` composes the published introspection port, so a consumer can
            // ask a run what state it is in without knowing the stores behind it.
            // It says EXPERIMENTAL because the shape of the port may still change.
            id = "runtime.inspect.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.50.0-rc1",
        ),
        CapabilityEntry(
            // Delivered, and delivered through a published seam: `pipelinek runs
            // cancel` composes the published control port, so a consumer can
            // close a run that no live process is working on. It says
            // EXPERIMENTAL because the shape of the port may still change.
            id = "runtime.cancel.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.50.0-rc1",
        ),
        CapabilityEntry(
            // Delivered, and delivered through a published seam: `pipelinek runs
            // recover` composes the published recover port, so a consumer can
            // close a run whose writer died without repeating its effects. It
            // says EXPERIMENTAL because the shape of the port may still change.
            id = "runtime.recover.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.50.0-rc1",
        ),
        CapabilityEntry(
            id = "output.read.digested.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.51.0-rc1",
        ),
        CapabilityEntry(
            id = "output.pin.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.51.0-rc1",
        ),
        CapabilityEntry(
            id = "output.refusal.retention.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.51.0-rc1",
        ),
        CapabilityEntry(
            // Announced, and NOT delivered by this build. The implementation
            // exists — the introspection adapter has a `runStructure` — and
            // NOTHING composes it: no command, no script, no example reaches
            // it. An id that a consumer can find but not use is a promise the
            // build cannot keep, so it says so. `runtime.inspect.v1` is the id
            // this build delivers.
            id = "runtime.structure.v1",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.53.0-rc1",
        ),
        CapabilityEntry(
            // Announced, and NOT delivered by this build, for the same reason as
            // `runtime.structure.v1`: the adapter has an `inspectOperation`, and
            // nothing composes it.
            id = "runtime.operation.v1",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.53.0-rc1",
        ),
        CapabilityEntry(
            // Announced, and NOT delivered by this build. The typed shape's `outcome` field used to
            // carry the step's TYPE, under a name that promised a result: a consumer compiled
            // against it read a different thing out of the same field, and no way to tell the two
            // apart. `runtime.eventshape.v2` is the id this build delivers.
            id = "runtime.eventshape.v1",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.54.0-rc1",
        ),
        CapabilityEntry(
            // Announced, and NOT delivered by this build. The typed shape this id named — the
            // per-event-type view of the event lane, with its own read port — was retired: its
            // only composer was an internal adapter that took the read port as an optional
            // parameter defaulting to null, and the whole plane went with it. A consumer that
            // negotiates this id finds nothing this build serves. The two facts the shape promised
            // live in the raw event lane instead: the verdict in `StepFinished.outcome` and the
            // step's type in `StepFinished.stepType`. The verdict's own id is
            // `events.stepoutcome.v1`.
            id = "runtime.eventshape.v2",
            status = CapabilityStatus.DEPRECATED,
            firstPublished = "v0.62.0",
        ),
        CapabilityEntry(
            // The step's verdict, published in the event that ends the step. Before this id existed
            // there was no way for a consumer to know whether a step succeeded: the terminal event
            // carried no result, and the only way to learn one was to join it with the failure event
            // — by a step index that does not say which stage the failure belongs to.
            id = "events.stepoutcome.v1",
            status = CapabilityStatus.PUBLISHED,
            firstPublished = "v0.62.0",
        ),
        CapabilityEntry(
            // The stage a failure belongs to, published in the failure event itself. Before this id
            // existed there was no way for a consumer to know which stage a failure came from: the
            // failure named the step and not the stage, and the step index means a different step in
            // each stage, so the only way to learn the stage was to join the failure with another
            // event. A failure that names no stage is not a failure in the first stage, and a
            // consumer that cannot tell those apart is guessing.
            id = "events.failurestage.v1",
            status = CapabilityStatus.PUBLISHED,
            firstPublished = "v0.62.0",
        ),
        CapabilityEntry(
            // The operation a step runs as, published in the step's own events for a step that runs
            // inside a parallel branch. The indices do not identify such a step: two branches of one
            // stage run steps with the same stage index and the same step index, and only this
            // identity tells them apart. It is absent for a step outside a branch, where the run,
            // the stage and the step already name the step.
            id = "events.stepoperation.v1",
            status = CapabilityStatus.PUBLISHED,
            firstPublished = "v0.98.0",
        ),
        CapabilityEntry(
            // The content an archive step captured, readable by the capture's identity from a
            // retained control root, through the published `CapturedContentReadPort`. A build
            // that does not list this id cannot serve the read-back, and a consumer learns that
            // here instead of from a failed read. It says EXPERIMENTAL because the shape of the
            // port may still change.
            id = CAPTURED_CONTENT_READ_CAPABILITY_ID,
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.100.0",
        ),
        CapabilityEntry(
            // The workspace file materializer, resolvable from the published runtime API: the
            // single implementation of confinement, collisions and executable permissions. A
            // build that does not list this id has no materializer to resolve, and a consumer
            // refuses explicitly instead of keeping a copy. EXPERIMENTAL because the shape of
            // the port may still change.
            id = WORKSPACE_FILE_MATERIALIZER_CAPABILITY_ID,
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.103.0",
        ),
        CapabilityEntry(
            // A stash read back by generation: the `generation` a `StashCreated` event states
            // and the published `StashGenerationReadPort` that serves its verified bytes from a
            // retained control root. A build that does not list this id states no generation and
            // serves none. EXPERIMENTAL because the shape of the port may still change.
            id = STASH_GENERATION_READ_CAPABILITY_ID,
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.103.0",
        ),
        CapabilityEntry(
            // A stash handed to a new run before its first stage: `run --stash-import <dir>` and
            // the `stashes` field of `run.start`, in the published import format. A build that
            // does not list this id does not know the option, and a consumer refuses instead of
            // sending it. EXPERIMENTAL because the format may still change.
            id = STASH_IMPORT_CAPABILITY_ID,
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.103.0",
        ),
        CapabilityEntry(
            // The tool provider sessions of the service: `tool.provider.*` and the
            // `toolProvider` field of `run.start`. A build that does not list this id serves
            // none of them and refuses a start that names one, and a consumer learns that here
            // instead of from a refused session. EXPERIMENTAL because the shape may still
            // change.
            id = "tools.provider.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.105.0",
        ),
        CapabilityEntry(
            // The tool provider sessions of a sealed service with no credential granted: a run may
            // name a tool provider and no credential provider, and the service serves its tools
            // while its child is given a credential broker that holds no local provider and
            // refuses every credential it is asked for. A build that does not list this id offers
            // no such run, so a consumer refuses explicitly instead of granting a credential
            // nobody will use. EXPERIMENTAL because the shape may still change.
            id = "tools.provider.withoutcredentials.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.108.0",
        ),
        CapabilityEntry(
            // The budget of a tool acquisition: a poll answers with the relative time an ask
            // has left and the time until it can no longer be renewed, and the provider renews
            // the slice while it works, bounded by the deadline of the run that asked and by
            // the longest ask a session allows. A build that does not list this id hands the
            // ask over with no budget and knows no renewal, so a consumer that needs the time
            // for a long installation refuses explicitly instead of racing a silent deadline.
            // A consumer that never renews reads the same poll as before, with no budget on
            // it. EXPERIMENTAL because the shape may still change.
            id = "tools.provider.acquirebudget.v1",
            status = CapabilityStatus.EXPERIMENTAL,
            firstPublished = "v0.108.0",
        ),
    )

    /** A single capability entry as exposed by the subcommand. */
    data class CapabilityEntry(
        val id: String,
        val status: CapabilityStatus,
        val firstPublished: String,
    )

    /**
     * What the build delivers, per capability.
     *
     * PUBLISHED and EXPERIMENTAL are delivered; DEPRECATED is announced and
     * not delivered. The distinction is what makes the catalogue usable by a
     * machine instead of decorative.
     */
    enum class CapabilityStatus {
        PUBLISHED,
        EXPERIMENTAL,
        DEPRECATED,
    }
}
