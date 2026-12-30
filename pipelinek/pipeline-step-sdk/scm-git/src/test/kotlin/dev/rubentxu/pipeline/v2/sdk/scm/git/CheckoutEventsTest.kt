package dev.rubentxu.pipeline.v2.sdk.scm.git

import dev.rubentxu.pipeline.v2.credentials.api.SecretPatternRegistry
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.GitCheckoutCompleted
import dev.rubentxu.pipeline.v2.events.GitCheckoutFailed
import dev.rubentxu.pipeline.v2.events.GitCheckoutStarted
import dev.rubentxu.pipeline.v2.events.GitPollChanged
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ProcessOutputChannel
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ProcessOutputRefusal
import dev.rubentxu.pipeline.v2.sdk.runtime.durable.ProcessOutputSink
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * What a checkout outcome becomes when it is published.
 *
 * **The guarantee.** Every event a checkout publishes is built here, with
 * the fields its published contract has always carried, and the one
 * free-text field — the failure reason, commonly made of what a failed git
 * command printed — is truncated and then scrubbed with the registry that
 * decides what a secret is in this run. A token in that text is never
 * published, in its literal form or in the encodings a command might print
 * it in. Which registry scrubs is chosen at publication: the transcript's
 * registry wins when it carries one, and the configured registry serves
 * the compositions that have no transcript carrying one.
 *
 * **The boundary.** The published reason is the first characters up to the
 * limit, scrubbed afterwards: a token straddling the limit is cut before
 * it is scrubbed, so what survives of it is a fragment no registry was
 * given to mask. The rows pin that order exactly, because scrubbing first
 * would publish a shorter reason with the marker standing where the cut
 * token began.
 *
 * **Why the sink is the oracle.** The published event types are the
 * contract readers consume, so the rows read the events back off a
 * capturing sink and assert on those objects: what is asserted here is
 * what a reader of the record receives, not the shape of the builder.
 */
class CheckoutEventsTest {

    @TempDir
    lateinit var temp: Path

    @Test
    fun `a failure reason carrying a token is published without the token`() {
        val sink = CapturingSink()
        eventsWith(registryWith(TOKEN)).failed(
            sink,
            RUN_ID,
            URL,
            BRANCH,
            "git clone failed for token $TOKEN over https",
            128,
        )

        val failure = sink.events.filterIsInstance<GitCheckoutFailed>().single()
        assertFalse(
            failure.reason.contains(TOKEN),
            "the published reason carries the token the command printed",
        )
        assertTrue(
            failure.reason.contains(SecretPatternRegistry.SCRUB_MARKER),
            "the token was masked, not silently dropped from the announcement",
        )
        assertEquals(128, failure.exitCode)
        assertEquals(RUN_ID, failure.runId)
        assertEquals(URL, failure.url)
        assertEquals(BRANCH, failure.branch)
        assertEquals(0L, failure.sequence, "the store assigns the durable sequence")
        assertEquals(Instant.EPOCH, failure.occurredAt)
        assertTrue(
            runCatching { UUID.fromString(failure.eventId) }.isSuccess,
            "the event identifier is a fresh random identifier",
        )
    }

    @Test
    fun `a failure reason carrying a token in an encoded form is published without it`() {
        val encoded = Base64.getEncoder().encodeToString(TOKEN.toByteArray(Charsets.UTF_8))
        val reason = publishedReason(
            registryWith(TOKEN),
            "git fetch failed with credential $encoded attached",
        )

        assertFalse(reason.contains(encoded), "the encoded form of the token was published")
        assertFalse(reason.contains(TOKEN), "the literal token was published")
        assertTrue(reason.contains(SecretPatternRegistry.SCRUB_MARKER))
    }

    @Test
    fun `a failure reason longer than the published limit is cut at the limit`() {
        val longReason = "a".repeat(300)

        assertEquals("a".repeat(256), publishedReason(registryWith(TOKEN), longReason))
    }

    @Test
    fun `a token beyond the published limit never reaches the announcement`() {
        val reason = "a".repeat(256) + TOKEN

        assertEquals("a".repeat(256), publishedReason(registryWith(TOKEN), reason))
    }

    @Test
    fun `a token straddling the published limit is cut before it is scrubbed`() {
        val reason = "a".repeat(250) + TOKEN

        assertEquals(
            "a".repeat(250) + TOKEN.take(6),
            publishedReason(registryWith(TOKEN), reason),
            "truncation happens first: the fragment that survives is published as cut, " +
                "with no marker standing where the rest of the token was",
        )
    }

    @Test
    fun `the transcript registry scrubs instead of the configured one`() {
        val transcriptRegistry = registryWith(TRANSCRIPT_TOKEN)
        val sink = CapturingSink()
        CheckoutEvents(
            configuredRegistry = registryWith(CONFIGURED_TOKEN),
            transcript = RecordingTranscript(transcriptRegistry),
            clock = FIXED_CLOCK,
        ).failed(sink, RUN_ID, URL, BRANCH, "failed with $TRANSCRIPT_TOKEN and $CONFIGURED_TOKEN", 128)

        val reason = sink.events.filterIsInstance<GitCheckoutFailed>().single().reason
        assertFalse(reason.contains(TRANSCRIPT_TOKEN), "the transcript secret was published")
        assertTrue(
            reason.contains(CONFIGURED_TOKEN),
            "the configured registry did not scrub: the transcript registry is the one " +
                "that decides what a secret is in this run",
        )
    }

    @Test
    fun `the configured registry scrubs when the transcript carries none`() {
        val sink = CapturingSink()
        CheckoutEvents(
            configuredRegistry = registryWith(TOKEN),
            transcript = RecordingTranscript(null),
            clock = FIXED_CLOCK,
        ).failed(sink, RUN_ID, URL, BRANCH, "failed with $TOKEN attached", 128)

        assertFalse(
            sink.events.filterIsInstance<GitCheckoutFailed>().single().reason.contains(TOKEN),
            "the token was published although the configured registry held it",
        )
    }

    @Test
    fun `started publishes the declared remote and the credential name only`() {
        val sink = CapturingSink()
        val credentialsId = CredentialsId("deploy-token")

        eventsWith(registryWith(TOKEN)).started(sink, RUN_ID, URL, BRANCH, credentialsId)

        val started = sink.events.filterIsInstance<GitCheckoutStarted>().single()
        assertEquals(RUN_ID, started.runId)
        assertEquals(URL, started.url)
        assertEquals(BRANCH, started.branch)
        assertEquals(0L, started.sequence)
        assertEquals(Instant.EPOCH, started.occurredAt)
        assertEquals(
            credentialsId,
            started.credentialsRef?.id,
            "the credential travels as its declared name, never as secret bytes",
        )
    }

    @Test
    fun `started without a declared credential publishes no credential reference`() {
        val sink = CapturingSink()

        eventsWith(registryWith(TOKEN)).started(sink, RUN_ID, URL, BRANCH, null)

        assertNull(sink.events.filterIsInstance<GitCheckoutStarted>().single().credentialsRef)
    }

    @Test
    fun `each published event carries a fresh identifier`() {
        val sink = CapturingSink()
        val events = eventsWith(registryWith(TOKEN))

        events.started(sink, RUN_ID, URL, BRANCH, null)
        events.started(sink, RUN_ID, URL, BRANCH, null)

        val ids = sink.events.filterIsInstance<GitCheckoutStarted>().map { it.eventId }
        assertEquals(2, ids.size)
        assertNotEquals(ids[0], ids[1], "two announcements of one checkout share an identifier")
    }

    @Test
    fun `pollChanged publishes nothing without a previous head`() {
        val sink = CapturingSink()

        eventsWith(registryWith(TOKEN)).pollChanged(sink, RUN_ID, URL, BRANCH, null, REMOTE_SHA)

        assertTrue(sink.events.isEmpty(), "the absence of a previous head was announced as a change")
    }

    @Test
    fun `pollChanged publishes nothing when the remote head did not move`() {
        val sink = CapturingSink()

        eventsWith(registryWith(TOKEN)).pollChanged(sink, RUN_ID, URL, BRANCH, REMOTE_SHA, REMOTE_SHA)

        assertTrue(sink.events.isEmpty(), "an unmoved head was announced as a change")
    }

    @Test
    fun `pollChanged publishes the previous and the new head when the remote moved`() {
        val sink = CapturingSink()

        eventsWith(registryWith(TOKEN)).pollChanged(sink, RUN_ID, URL, BRANCH, LOCAL_SHA, REMOTE_SHA)

        val changed = sink.events.filterIsInstance<GitPollChanged>().single()
        assertEquals(LOCAL_SHA, changed.previousSha)
        assertEquals(REMOTE_SHA, changed.newSha)
        assertEquals(RUN_ID, changed.runId)
        assertEquals(URL, changed.url)
        assertEquals(BRANCH, changed.branch)
        assertEquals(0L, changed.sequence)
        assertEquals(Instant.EPOCH, changed.occurredAt)
    }

    @Test
    fun `completed publishes the held commit and the measured duration`() {
        val sink = CapturingSink()

        eventsWith(registryWith(TOKEN)).completed(
            sink,
            RUN_ID,
            URL,
            BRANCH,
            REMOTE_SHA,
            temp,
            changelogDeclared = true,
            durationMs = 250L,
        )

        val completed = sink.events.filterIsInstance<GitCheckoutCompleted>().single()
        assertEquals(REMOTE_SHA, completed.sha)
        assertEquals(250L, completed.durationMs)
        assertEquals(temp.resolve("changelog.txt").toString(), completed.changelogPath)
        assertEquals(RUN_ID, completed.runId)
        assertEquals(URL, completed.url)
        assertEquals(BRANCH, completed.branch)
        assertEquals(0L, completed.sequence)
        assertEquals(Instant.EPOCH, completed.occurredAt)
    }

    @Test
    fun `completed without a declared changelog publishes no path`() {
        val sink = CapturingSink()

        eventsWith(registryWith(TOKEN)).completed(
            sink,
            RUN_ID,
            URL,
            BRANCH,
            REMOTE_SHA,
            temp,
            changelogDeclared = false,
            durationMs = 250L,
        )

        assertEquals(
            "",
            sink.events.filterIsInstance<GitCheckoutCompleted>().single().changelogPath,
        )
    }

    @Test
    fun `a refused failure record travels as the typed loss of that record`() {
        val events = eventsWith(registryWith(TOKEN))

        val refused = assertThrows(CheckoutRecordRefused::class.java) {
            events.failed(RefusingSink(), RUN_ID, URL, BRANCH, "failed with $TOKEN", 128)
        }

        assertEquals("GitCheckoutFailed", refused.eventKind)
        assertEquals("the store refused the write", refused.cause?.message)
    }

    @Test
    fun `a refused started record travels as the typed loss of that record`() {
        val events = eventsWith(registryWith(TOKEN))

        val refused = assertThrows(CheckoutRecordRefused::class.java) {
            events.started(RefusingSink(), RUN_ID, URL, BRANCH, null)
        }

        assertEquals("GitCheckoutStarted", refused.eventKind)
    }

    /** The events built over [registry], with no transcript in the composition. */
    private fun eventsWith(registry: SecretPatternRegistry): CheckoutEvents =
        CheckoutEvents(configuredRegistry = registry, transcript = null, clock = FIXED_CLOCK)

    /** The reason one failure announcement publishes for [reason] under [registry]. */
    private fun publishedReason(registry: SecretPatternRegistry, reason: String): String {
        val sink = CapturingSink()
        eventsWith(registry).failed(sink, RUN_ID, URL, BRANCH, reason, 128)
        return sink.events.filterIsInstance<GitCheckoutFailed>().single().reason
    }

    /** A registry holding exactly [secrets], the way a run registers its credentials. */
    private fun registryWith(vararg secrets: String): SecretPatternRegistry =
        SecretPatternRegistry().apply { secrets.forEach { addSecretValue(it) } }

    /** A sink that keeps every event it was asked to write, in order. */
    private class CapturingSink : EventSink {
        val events = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            events.add(event)
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = events.asSequence()
    }

    /** A sink that refuses every write the way a durable store refuses a record. */
    private class RefusingSink : EventSink {
        override fun append(event: DomainEvent) {
            error("the store refused the write")
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = emptySequence()
    }

    /** A transcript carrying [secretPatterns] and discarding the bytes it is handed. */
    private class RecordingTranscript(
        override val secretPatterns: SecretPatternRegistry?,
    ) : GitTranscript {

        override fun sink(channel: ProcessOutputChannel): ProcessOutputSink =
            object : ProcessOutputSink {
                override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit

                override fun refusal(): ProcessOutputRefusal? = null

                override fun close() = Unit
            }
    }

    private companion object {
        val FIXED_CLOCK: Clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)

        const val RUN_ID = "run-1"
        const val URL = "https://example.invalid/org/repo.git"
        const val BRANCH = "main"
        const val LOCAL_SHA = "2222222222222222222222222222222222222222"
        const val REMOTE_SHA = "1111111111111111111111111111111111111111"
        const val TOKEN = "canary-token-value-1234"
        const val TRANSCRIPT_TOKEN = "transcript-token-value-99"
        const val CONFIGURED_TOKEN = "configured-token-value-77"
    }
}
