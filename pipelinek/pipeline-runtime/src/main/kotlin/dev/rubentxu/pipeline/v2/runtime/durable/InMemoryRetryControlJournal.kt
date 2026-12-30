package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.BlockSegment
import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
import dev.rubentxu.pipeline.v2.domain.durable.RetryControlRowSnapshot

/**
 * In-memory adapter of [RetryControlJournal] under the same laws as the
 * file-based adapter, minus the file: foreign fingerprints are refused,
 * a status update requires the row to exist, and [readState] routes
 * child rows into the same buckets. The laws are the point, not the
 * storage: an adapter that answered whatever it was told would let the
 * loop pass against behaviour the durable adapter refuses.
 */
class InMemoryRetryControlJournal(
    private val childRowReader: ChildRowReader = NullChildRowReader,
) : RetryControlJournal {

    private val lock = Any()
    private val rowsByControlOpId = mutableMapOf<String, MutableMap<Int, RetryControlRowSnapshot>>()

    override fun beginAttempt(
        controlOpId: String,
        attempt: Int,
        fingerprint: Fingerprint,
        status: OperationStatus,
    ) {
        require(attempt >= 1) { "attempt must be >= 1, got $attempt" }
        synchronized(lock) {
            val rows = rowsByControlOpId.getOrPut(controlOpId) { mutableMapOf() }
            val prior = rows[attempt]
            if (prior != null) {
                if (prior.fingerprint != fingerprint) {
                    throw RetryControlJournalDivergenceException(
                        "beginAttempt fingerprint mismatch for $controlOpId@$attempt",
                    )
                }
                if (prior.status == status) return
            }
            val agreed = rows.values.firstOrNull()?.fingerprint
            if (agreed != null && agreed != fingerprint) {
                throw RetryControlJournalDivergenceException(
                    "beginAttempt fingerprint mismatch for $controlOpId@$attempt",
                )
            }
            rows[attempt] = RetryControlRowSnapshot(attempt, status, fingerprint)
        }
    }

    override fun updateStatus(
        controlOpId: String,
        attempt: Int,
        status: OperationStatus,
        fingerprint: Fingerprint,
    ) {
        synchronized(lock) {
            val rows = rowsByControlOpId[controlOpId]
            val prior = rows?.get(attempt)
                ?: throw IllegalStateException(
                    "updateStatus: no control row for $controlOpId@$attempt; call beginAttempt first",
                )
            if (prior.fingerprint != fingerprint) {
                throw RetryControlJournalDivergenceException(
                    "updateStatus fingerprint mismatch for $controlOpId@$attempt",
                )
            }
            if (prior.status == status) return
            rows[attempt] = prior.copy(status = status)
        }
    }

    override fun readState(
        controlOpId: String,
        runId: String,
        stageIndex: Int,
        stepIndex: Int,
        parentBodyPath: List<BlockSegment>,
        maxAttempts: Int,
        currentFingerprint: Fingerprint,
    ): RetryControlState {
        val rows = synchronized(lock) {
            rowsByControlOpId[controlOpId]?.values?.sortedBy { it.attempt } ?: emptyList()
        }
        val childRows = childRowReader.childrenForControlOpId(
            controlOpId = controlOpId,
            runId = runId,
            stageIndex = stageIndex,
            stepIndex = stepIndex,
            parentBodyPath = parentBodyPath,
            maxAttempts = maxAttempts,
        )
        return RetryControlState(
            controlRows = rows,
            childrenByAttempt = childRows.filter { it.attempt >= 1 }.groupBy { it.attempt },
            preControlChildren = childRows.filter { it.attempt < 1 },
        )
    }
}
