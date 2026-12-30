package dev.rubentxu.pipeline.v2.output.store

import dev.rubentxu.pipeline.v2.output.OutputPin
import dev.rubentxu.pipeline.v2.output.OutputPinId
import dev.rubentxu.pipeline.v2.output.OutputStreamId
import dev.rubentxu.pipeline.v2.output.PruneAuthorisation
import dev.rubentxu.pipeline.v2.output.PruneRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The guarantee: a pinned directory survives until its pin is released, and a run is only
 * prunable when every directory consult answered empty.
 *
 * The capacity this serves: a release that respects the pins, decided WITHOUT a filesystem —
 * the answers are facts already read, and the caller performs the deletion. The first retained
 * directory in consultation order decides the run answer; an unreadable substrate refuses;
 * no directory at all refuses as an unknown run.
 */
class SegmentPruningTest {

    private val pin = pinOf(stream = "run-1/op-1/stdout", range = 0L..10L)
    private val nobody = DirectoryPinAnswer.Answered(emptyList())
    private val pinned = DirectoryPinAnswer.Answered(listOf(pin))
    private val unavailable = DirectoryPinAnswer.Unavailable("the pin manifest could not be read")
    private val consulted = PruneAuthorisation.Consulted(pin.stream, pin.range, listOf(pin))

    @Test
    fun `the run decision over consult answers already read`() {
        assertEquals(
            PruneAuthorisation.Refused(PruneRefusal.StorageError("unknown run run-1")),
            SegmentPruning.runDecision("run-1", emptySequence()),
            "no directory: the run is unknown to this store",
        )
        assertEquals(
            PruneAuthorisation.Granted,
            SegmentPruning.runDecision("run-1", sequenceOf(nobody, nobody)),
            "every directory answered empty: nothing holds the run",
        )
        assertEquals(
            consulted,
            SegmentPruning.runDecision("run-1", sequenceOf(nobody, pinned)),
            "the second directory is pinned: the run is held, naming that pin",
        )
        assertEquals(
            consulted,
            SegmentPruning.runDecision("run-1", sequenceOf(pinned, unavailable)),
            "pinned before unavailable: the first retained directory decides",
        )
        assertEquals(
            PruneAuthorisation.Refused(PruneRefusal.SubstrateUnavailable),
            SegmentPruning.runDecision("run-1", sequenceOf(unavailable, pinned)),
            "unavailable before pinned: \"I could not find out\" refuses, never granted",
        )
    }

    @Test
    fun `a pinned directory holds the run until its pin is released`() {
        assertEquals(
            consulted,
            SegmentPruning.runDecision("run-1", sequenceOf(pinned)),
            "while the pin stands, the run may not be pruned",
        )
        assertEquals(
            PruneAuthorisation.Granted,
            SegmentPruning.runDecision("run-1", sequenceOf(nobody)),
            "released — the same directory now answers empty — the run may be pruned",
        )
    }

    @Test
    fun `the first retained directory decides without reading the rest`() {
        var consultedCount = 0
        val answers = sequence {
            consultedCount++
            yield(pinned)
            consultedCount++
            yield(unavailable)
        }

        val decision = SegmentPruning.runDecision("run-1", answers)

        assertEquals(consulted, decision, "the pinned first directory is the answer")
        assertEquals(1, consultedCount, "the answer after the retaining directory was never read")
    }

    private fun pinOf(stream: String, range: LongRange): OutputPin = OutputPin(
        OutputPinId("pin-1"), OutputStreamId(stream), range, "holder-1", "held for a read", 0L, null,
    )
}
