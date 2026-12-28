package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The decoding of a refusal document.
 *
 * The facts each kind of [ServiceRefusal] carries are read here and nowhere else, so a
 * refusal cannot lose a fact on the way in. A document whose kind is none of the closed
 * vocabulary is not a refusal of this protocol and decodes to null.
 */
internal object ServiceRefusalWire {

    /**
     * The refusal [document] carries.
     *
     * A total reading: the kinds of [ServiceRefusal] are closed, and a
     * document whose kind is none of them is not a refusal of this protocol.
     * The facts each kind carries are read here and nowhere else, so a
     * refusal cannot lose a fact on the way in.
     *
     * ## Why the vocabulary is read in THREE families
     *
     * Because the refusals are about three different things —the facts of a
     * RUN, the names of a START and the door of the SERVICE— and a single flat
     * reading of them grows with every kind that is added until it stops
     * being readable. The families are read apart and the KIND says which one
     * reads it, so the next refusal is added in the family it belongs to.
     */
    fun decode(document: JsonObject): ServiceRefusal? {
        val kind = document["kind"]?.jsonPrimitive?.contentOrNull ?: return null
        return when (kind) {
            "unknown-run", "held-by-another", "inconsistent-lease-state",
            "unknown-operation", "run-not-authorized", "invalid-cursor",
            "cursor-beyond-tail" -> decodeRunRefusal(kind, document)

            "start-not-authorized", "script-not-admitted", "workspace-not-admitted",
            "idempotency-conflict", "too-many-supervised-runs", "run-start-refused",
            "run-configuration-refused", "parameters-refused" ->
                decodeStartRefusal(kind, document)

            "cancel-not-authorized", "run-cancel-refused" ->
                decodeCancelRefusal(kind, document)

            "answer-not-authorized", "input-answer-refused" ->
                decodeInputRefusal(kind, document)

            "configuration-provider-refused", "credential-provider-refused", "tool-provider-refused" ->
                decodeProviderRefusal(kind, document)

            else -> decodeServiceRefusal(kind, document)
        }
    }

    /**
     * The refusal about a PROVIDER session, of configuration or of credentials, or null when [kind]
     * is not one.
     *
     * The two live together because they have the same shape: a reason and a detail, and neither
     * of them ever carries a value. A client that read one as the other would repair the wrong
     * session, which is why they are two words and not one.
     */
    private fun decodeProviderRefusal(kind: String, document: JsonObject): ServiceRefusal? {
        return when (kind) {
        "configuration-provider-refused" -> ServiceRefusal.ConfigurationProviderRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
        "credential-provider-refused" -> ServiceRefusal.CredentialProviderRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
        "tool-provider-refused" -> ServiceRefusal.ToolProviderRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
            else -> null
        }
    }

    /**
     * The refusal about the QUESTIONS of a run, or null when [kind] is not one.
     */
    private fun decodeInputRefusal(kind: String, document: JsonObject): ServiceRefusal? {
        return when (kind) {
            "answer-not-authorized" -> ServiceRefusal.AnswerNotAuthorized
            "input-answer-refused" -> ServiceRefusal.InputAnswerRefused(
                document.str("reason") ?: return null,
                document.str("detail") ?: return null,
            )
            else -> null
        }
    }

    /**
     * The refusal about the CANCELLATION of a run, or null when [kind] is not one.
     */
    private fun decodeCancelRefusal(kind: String, document: JsonObject): ServiceRefusal? {
        return when (kind) {
        "cancel-not-authorized" -> ServiceRefusal.CancelNotAuthorized
        "run-cancel-refused" -> ServiceRefusal.RunCancelRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
            else -> null
        }
    }

    /**
     * The refusal about the facts of a RUN, or null when [kind] is not one.
     */
    private fun decodeRunRefusal(kind: String, document: JsonObject): ServiceRefusal? {
        return when (kind) {
        "unknown-run" -> ServiceRefusal.UnknownRun(document.str("runId") ?: return null)
        "held-by-another" -> ServiceRefusal.HeldByAnother(
            document.str("heldBy") ?: return null,
            document.long("fencingToken") ?: return null,
        )
        "inconsistent-lease-state" -> ServiceRefusal.Inconsistent(document.str("details") ?: return null)
        "unknown-operation" -> ServiceRefusal.UnknownRunOperation(
            document.str("operationId") ?: return null,
            document.long("attempt")?.toInt() ?: return null,
        )
        "run-not-authorized" -> ServiceRefusal.RunNotAuthorized(document.str("runId") ?: return null)
        "invalid-cursor" -> ServiceRefusal.InvalidCursor(
            document.str("cursor") ?: return null,
            document.str("expected") ?: return null,
        )
        "cursor-beyond-tail" -> ServiceRefusal.CursorBeyondTail(
            document.str("runId") ?: return null,
            document.long("requestedSequence") ?: return null,
            document.long("tailSequence") ?: return null,
        )
            else -> null
        }
    }

    /**
     * The refusal about the names of a START, or null when [kind] is not one.
     */
    private fun decodeStartRefusal(kind: String, document: JsonObject): ServiceRefusal? {
        return when (kind) {
        "start-not-authorized" -> ServiceRefusal.StartNotAuthorized
        "script-not-admitted" -> ServiceRefusal.ScriptNotAdmitted(document.str("script") ?: return null)
        "workspace-not-admitted" -> ServiceRefusal.WorkspaceNotAdmitted(
            document.str("workspace") ?: return null,
        )
        "idempotency-conflict" -> ServiceRefusal.IdempotencyConflict(document.str("key") ?: return null)
        "too-many-supervised-runs" -> ServiceRefusal.TooManySupervisedRuns
        "run-start-refused" -> ServiceRefusal.RunStartRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
        "run-configuration-refused" -> ServiceRefusal.RunConfigurationRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
        "parameters-refused" -> ServiceRefusal.ParametersRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
            else -> null
        }
    }

    /**
     * The refusal about the door of the SERVICE, or null when [kind] is not one.
     */
    private fun decodeServiceRefusal(kind: String, document: JsonObject): ServiceRefusal? {
        return when (kind) {
        "not-configured-control-root" -> ServiceRefusal.NotConfiguredControlRoot
        "not-configured-event-plane" -> ServiceRefusal.NotConfiguredEventPlane
        "not-configured-output-plane" -> ServiceRefusal.NotConfiguredOutputPlane
        "storage-failed" -> ServiceRefusal.StorageFailed(document.str("cause") ?: return null)
        "incompatible-protocol" -> ServiceRefusal.IncompatibleProtocol
        "malformed-request" -> ServiceRefusal.MalformedRequest
        "request-too-large" -> ServiceRefusal.RequestTooLarge
        "too-many-connections" -> ServiceRefusal.TooManyConnections
        "unknown-op" -> ServiceRefusal.UnknownOp
        "output-plane-refused" -> ServiceRefusal.OutputPlaneRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
        "not-authorized" -> ServiceRefusal.NotAuthorized
        "too-many-subscriptions" -> ServiceRefusal.TooManySubscriptions
        "describe-parameters-refused" -> ServiceRefusal.DescribeParametersRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
        "configuration-provider-refused" -> ServiceRefusal.ConfigurationProviderRefused(
            document.str("reason") ?: return null,
            document.str("detail") ?: return null,
        )
            else -> null
        }
    }

    /** The string [key] holds, or null when it does not hold a string. */
    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    /** The long [key] holds, or null when it does not hold one. */
    private fun JsonObject.long(key: String): Long? =
        this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}
