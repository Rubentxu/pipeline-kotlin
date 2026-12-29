package dev.rubentxu.pipeline.v2.runtime.durable

import dev.rubentxu.pipeline.v2.domain.durable.Fingerprint
import dev.rubentxu.pipeline.v2.domain.durable.OperationStatus
// WaitUntilControlState is in the same package — no import needed.

/**
 * Durable control journal for the waitUntil predicate polling loop.
 * ## Single-writer law
 * The waitUntil aggregate loop in `WaitUntilEngine` is the only caller of journal
 * operations. Child executors, step handlers, and event projectors MUST NOT mutate
 * the control file.
 * ## Persist-before-effects contract
 * A journal operation writes its state to durable storage BEFORE returning. The caller
 * MUST launch any child effect only after the operation has returned without throwing.
 * ## Scope
 * This interface is the wiring point the coordinator uses. Implementations
 * persist before effects; the nullable default (`= null`) in the
 * coordinator preserves bare constructions without a journal.
 * ## Fingerprint law
 * Every persisted row for one invocation carries the same fingerprint,
 * preserved per row on read. A new attempt, or a readback, whose rows
 * disagree on fingerprint — or disagree with the current contract
 * fingerprint at reconciliation — is a divergence and no effect follows.
 * The controlOpId identifies the logical invocation; it is not derived
 * from the fingerprint, so changed rules arrive under the same identity.
*/
interface WaitUntilControlJournal {

    /**
     * Persist a control row indicating that poll attempt [attempt] has started
     * with the given [fingerprint] and aggregate [status] (typically
     * [OperationStatus.RUNNING] or [OperationStatus.PENDING]).
     * Idempotent for the same (controlOpId, attempt, fingerprint) triple.
     * A second call with a different fingerprint throws
     * [WaitUntilControlJournalDivergenceException], as does a new attempt
     * whose fingerprint differs from the one every persisted row for this
     * invocation agrees on; in both cases nothing is written.
     * ## Persist-before-effects
     * MUST be called BEFORE launching any predicate body effect for this attempt.
*/
    fun beginAttempt(
        controlOpId: String,
        attempt: Int,
        currentBackoffMs: Long,
        fingerprint: Fingerprint,
        status: OperationStatus,
    )

    /**
     * Update the aggregate status of an existing attempt. Throws
     * [WaitUntilControlJournalDivergenceException] if the persisted fingerprint
     * differs from [fingerprint]. The control row is rewritten via a
     * temp file moved over the control file.
*/
    fun updateStatus(
        controlOpId: String,
        attempt: Int,
        status: OperationStatus,
        fingerprint: Fingerprint,
    )

    /**
     * Read the durable state for one waitUntil logical invocation.
     * Returns [WaitUntilControlState] carrying the persisted control rows.
*/
    fun readState(
        controlOpId: String,
        initialRecurrencePeriodMs: Long,
        maxBackoffMs: Long,
        currentFingerprint: Fingerprint,
    ): WaitUntilControlState

    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/**
 * Thrown when a write would produce a control row whose fingerprint conflicts
 * with the persisted one. Fail-closed on contract divergence.
*/
class WaitUntilControlJournalDivergenceException(message: String) : IllegalStateException(message)
