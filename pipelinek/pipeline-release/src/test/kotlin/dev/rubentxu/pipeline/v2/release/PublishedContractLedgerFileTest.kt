package dev.rubentxu.pipeline.v2.release

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The exception ledger of THIS repository decodes with the strict codec the gate uses.
 *
 * A ledger edit that the codec cannot read would surface only when the
 * compatibility comparison runs against a published release, long after the
 * change merged. This witness reads the real file at the path the build
 * handed over, so the document it decodes is the one the build declares as an
 * input of this lane.
 */
class PublishedContractLedgerFileTest {

    @Test
    fun `the ledger of the repository decodes and every entry names what it authorizes`() {
        val ledger = PublishedContractLedgerCodec.decode(Files.readString(ledgerPath()))

        assertTrue(ledger.entries.isNotEmpty(), "the ledger decoded to no entry at all")
        val blank = ledger.entries.filter { it.module.isBlank() || it.sha.isBlank() }
        assertTrue(blank.isEmpty(), "entries that name no module or no commit: $blank")
    }

    private fun ledgerPath() = Paths.get(
        System.getProperty("pipeline.publishedContractLedger")
            ?: error(
                "the test needs the ledger of the repository, and the build did not hand it " +
                    "over. A witness that cannot find the document it is about proves nothing.",
            ),
    )
}
