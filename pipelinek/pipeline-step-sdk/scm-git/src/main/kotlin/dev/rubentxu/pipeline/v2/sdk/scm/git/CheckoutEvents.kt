package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.CredentialsRef
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.GitCheckoutCompleted
import dev.rubentxu.pipeline.v2.events.GitCheckoutFailed
import dev.rubentxu.pipeline.v2.events.GitCheckoutStarted
import dev.rubentxu.pipeline.v2.events.GitPollChanged
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * The semantic events a checkout publishes, translated in one place.
 *
 * **Why the translation lives here and the process elsewhere.** The executor
 * owns the git process, the clocks and the credentials; this class owns only
 * what an outcome becomes once it is published: the event shape, the order
 * keys, the identifier and the redaction of the one free-text field. The
 * sink arrives with each call because the sink belongs to the request, not
 * to the composition: two checkouts of one executor may publish to different
 * records, and the record is where [DomainEvent.sequence] is assigned. Every
 * event built here claims sequence zero, which the store reads as "assign
 * the durable sequence": a step ordinal stamped here would collide with
 * every other event of the run that claimed the same number.
 *
 * **Process bytes are not events.** Git's stdout and stderr belong to the
 * transcript, the channel built for process output; the event plane carries
 * semantic facts about what the checkout did. A failure reaches a reader
 * through the one field built for it, [GitCheckoutFailed.reason], and that
 * field is truncated and scrubbed here, at the only publication seam, so a
 * call site cannot publish a token it happened to carry in its message: the
 * scrub is not a courtesy each caller remembers, it is the shape of the
 * method. Truncation comes first, exactly as the field has always been
 * built: the published reason is the first [MAX_REASON_LENGTH] characters,
 * scrubbed.
 *
 * **Which registry scrubs is decided at each publication.** The host
 * transcript carries the run's registry, and the run's diagnostics are
 * scrubbed with that same registry, so the transcript and the failure
 * announcement agree on what a secret is. The registry wired into the
 * executor remains for compositions that have a registry and no transcript,
 * and it is consulted only when the transcript carries none. Choosing at
 * publication time, instead of freezing a registry at construction, keeps
 * that choice part of the behaviour rather than a value captured before the
 * run existed.
 *
 * **A record that cannot be written is not a warning.** The sink is where
 * the run's memory of the checkout lives, so a write it refuses takes the
 * fact away. Printing a warning and letting the checkout carry on would let
 * it do work, report success and leave the record saying nothing. Every
 * publication therefore travels through [append], which turns a refusal
 * into a [CheckoutRecordRefused] naming the event kind that was lost; the
 * caller decides what that refusal ends, and the refusal is never mistaken
 * for the outcome it failed to publish.
 *
 * @param configuredRegistry the registry wired into the executor at
 *   composition time, used when the transcript carries none.
 * @param transcript the host's transcript destination, whose registry wins
 *   over [configuredRegistry] whenever it carries one. Null means this
 *   composition has no transcript and the configured registry decides.
 * @param clock the civil clock that stamps each event. It never measures a
 *   duration: the caller measures once from a monotonic source and hands
 *   the reading in.
 */
internal class CheckoutEvents(
    private val configuredRegistry: SecretPatternRegistry,
    private val transcript: GitTranscript?,
    private val clock: Clock,
) {

    /**
     * Publishes that the checkout started, before any credential is applied
     * and before any process is spawned.
     *
     * The credential travels as its declared reference, a name and nothing
     * else: no secret bytes are ever published here, and a reader that needs
     * the credential resolves the name against the store itself.
     *
     * @param sink the record of the request being published.
     * @param runId the run the checkout belongs to.
     * @param url the remote the run declared.
     * @param branch the branch the run declared.
     * @param credentialsId the credential the run declared, or null when it
     *   declared none and runs unauthenticated by design.
     * @throws CheckoutRecordRefused when the sink refuses the write.
     */
    fun started(
        sink: EventSink,
        runId: String,
        url: String,
        branch: String,
        credentialsId: CredentialsId?,
    ) {
        append(
            sink,
            GitCheckoutStarted(
                eventId = newEventId(),
                runId = runId,
                sequence = 0L,
                occurredAt = Instant.now(clock),
                url = url,
                branch = branch,
                credentialsRef = credentialsId?.let { CredentialsRef(it) },
            ),
        )
    }

    /**
     * Publishes that the declared remote head moved since the last checkout.
     *
     * **Absence is not a change.** No previous head, or a previous head equal
     * to the declared one, publishes nothing: there is no movement to
     * announce, and announcing one would send a reader looking for a change
     * that never happened. A refusal to write the announcement is a
     * different fact from the absence of one, and it travels as
     * [CheckoutRecordRefused], never as silence.
     *
     * @param sink the record of the request being published.
     * @param runId the run the checkout belongs to.
     * @param url the remote the run declared.
     * @param branch the branch the run declared.
     * @param previousSha the head recorded by the previous checkout, or null
     *   when there is none to compare against.
     * @param newSha the head the remote now declares.
     * @throws CheckoutRecordRefused when the sink refuses the write.
     */
    fun pollChanged(
        sink: EventSink,
        runId: String,
        url: String,
        branch: String,
        previousSha: String?,
        newSha: String,
    ) {
        if (previousSha == null || previousSha == newSha) return
        append(
            sink,
            GitPollChanged(
                eventId = newEventId(),
                runId = runId,
                sequence = 0L,
                occurredAt = Instant.now(clock),
                url = url,
                branch = branch,
                previousSha = previousSha,
                newSha = newSha,
            ),
        )
    }

    /**
     * Publishes that the checkout failed, with its reason redacted.
     *
     * The reason is the one free-text field any checkout event carries, and
     * it is commonly built from what a failed git command printed, token
     * included. It is built here and nowhere else: truncated to the first
     * [MAX_REASON_LENGTH] characters and then scrubbed with the registry
     * that decides what a secret is in this run, so the published text can
     * never carry a registered secret, in any of its encodings, past this
     * seam. What the caller returns as its failure is its own business and
     * is not this text: the typed failure travels unscrubbed to the caller
     * that classifies it, and only the announcement is redacted.
     *
     * @param sink the record of the request being published.
     * @param runId the run the checkout belongs to.
     * @param url the remote the run declared.
     * @param branch the branch the run declared.
     * @param reason what stopped the checkout, in the words built next to
     *   the effect that stopped; truncated and scrubbed before publication.
     * @param exitCode the exit code the announcement carries: the failed
     *   command's own, or the conventional code for a failure with no
     *   command behind it. Deciding it is the caller's; publishing it is
     *   this method's.
     * @throws CheckoutRecordRefused when the sink refuses the write.
     */
    fun failed(
        sink: EventSink,
        runId: String,
        url: String,
        branch: String,
        reason: String,
        exitCode: Int,
    ) {
        append(
            sink,
            GitCheckoutFailed(
                eventId = newEventId(),
                runId = runId,
                sequence = 0L,
                occurredAt = Instant.now(clock),
                url = url,
                branch = branch,
                reason = scrubSecrets(reason.take(MAX_REASON_LENGTH)),
                exitCode = exitCode,
            ),
        )
    }

    /**
     * Publishes that the checkout completed, with the duration the caller
     * measured.
     *
     * The duration arrives already measured, read once from a monotonic
     * source by the caller that owns that source: an event and the result
     * published beside it must carry the same value, and the only way they
     * agree is for one reading to be handed to both. The civil clock stamps
     * this event and measures nothing.
     *
     * @param sink the record of the request being published.
     * @param runId the run the checkout belongs to.
     * @param url the remote the run declared.
     * @param branch the branch the run declared.
     * @param sha the commit the working tree holds, read back from the tree.
     * @param workspaceRoot the root the changelog is appended to when the
     *   run declared one.
     * @param changelogDeclared whether the run declared a changelog; when
     *   false the event names no path, an empty text.
     * @param durationMs the single monotonic reading of this checkout.
     * @throws CheckoutRecordRefused when the sink refuses the write.
     */
    fun completed(
        sink: EventSink,
        runId: String,
        url: String,
        branch: String,
        sha: String,
        workspaceRoot: Path,
        changelogDeclared: Boolean,
        durationMs: Long,
    ) {
        append(
            sink,
            GitCheckoutCompleted(
                eventId = newEventId(),
                runId = runId,
                sequence = 0L,
                occurredAt = Instant.now(clock),
                url = url,
                branch = branch,
                sha = sha,
                changelogPath = if (changelogDeclared) {
                    workspaceRoot.resolve("changelog.txt").toString()
                } else {
                    ""
                },
                durationMs = durationMs,
            ),
        )
    }

    /**
     * Scrubs [text] with the registry that decides what is a secret in this
     * run, chosen now, at the moment of publication.
     */
    private fun scrubSecrets(text: String): String =
        (transcript?.secretPatterns ?: configuredRegistry).scrub(text)

    /**
     * Writes [event] to [sink], turning a refusal into the typed loss of
     * that fact. The kind travels with the refusal so an operator can tell
     * which record was lost instead of reading a bare store failure.
     */
    private fun append(sink: EventSink, event: DomainEvent) {
        try {
            sink.append(event)
        } catch (e: Exception) {
            throw CheckoutRecordRefused(event.kind, e)
        }
    }

    private fun newEventId(): String = UUID.randomUUID().toString()

    companion object {

        /**
         * The most of a failure reason any announcement publishes, in
         * characters, counted before scrubbing.
         */
        internal const val MAX_REASON_LENGTH = 256
    }
}
