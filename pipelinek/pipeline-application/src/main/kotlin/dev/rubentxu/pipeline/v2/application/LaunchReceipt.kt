package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.runtime.durable.RunOwnerId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path

/**
 * Typed
 * machine-verifiable receipt of a pipeline invocation.
 * Emitted on **stdout** as a single line of JSON once the launch
 * sequence is complete. A consumer that reads the line is
 * guaranteed that:
 *  - The [runId] has been assigned by.
 *  - The [correlationId] has been bound to the [runId] in the
 *    [dev.rubentxu.pipeline.v2.events.RunCorrelated] event.
 *  - The [ownerId] is the writer authority for this run.
 * **Launched is a guarantee of LAUNCH, not of DURABILITY.**
 * Two modes emit the same `pipelinek.launch/1` schema:
 *  - **Durable mode** (`--db <path>`): the run is recorded in
 *    a SQLite journal and an advisory FileChannel lease is
 *    acquired on the control root. A subsequent process can
 *    `--resume` against the same `--db` to find the run by
 *    [runId] and continue from the last durable state.
 *  - **Non-durable mode** (in-memory): no journal is written
 *    and no lease is acquired. A crash of the process loses
 *    the run; `--resume` has no state to find.
 * Consumers that need the durable/non-durable distinction must
 * infer it from the invocation (`--db <path>` was supplied) or
 * from the [dev.rubentxu.pipeline.v2.output.OutputRefusal]
 * stream's `recoveryGate`. The schema does not encode the
 * mode; doing so would be a breaking change to consumers
 * that already parse the receipt.
 * The line is schema-versioned. The [SCHEMA] constant is the
 * authoritative version. Incompatible changes bump to
 * `pipelinek.launch/2`. Consumers MUST parse by [SCHEMA].
 * @see for the channel and schema rationale
 * @see for the durability semantics
*/
@Serializable
data class LaunchReceipt(
    val schema: String = SCHEMA,
    val runId: String,
    val correlationId: String,
    val ownerId: String,
    val startedAtMs: Long,
    val controlDir: String? = null,
    val status: LaunchStatus,
) {
    companion object {
        const val SCHEMA: String = "pipelinek.launch/1"

        /**
         * Build a successful [LaunchReceipt] from typed inputs.
*/
        fun launched(
            runId: RunId,
            correlationId: CorrelationId,
            ownerId: RunOwnerId,
            startedAtMs: Long,
            controlDir: Path?,
        ): LaunchReceipt = LaunchReceipt(
            runId = runId.value,
            correlationId = correlationId.value,
            ownerId = ownerId.value,
            startedAtMs = startedAtMs,
            controlDir = controlDir?.toString(),
            status = LaunchStatus.Launched,
        )

        /**
         * Build a refused [LaunchReceipt] (admission or pre-launch failure).
*/
        fun refused(
            correlationId: CorrelationId,
            reason: String,
            startedAtMs: Long,
        ): LaunchReceipt = LaunchReceipt(
            runId = "",
            correlationId = correlationId.value,
            ownerId = "",
            startedAtMs = startedAtMs,
            controlDir = null,
            status = LaunchStatus.Refused(reason = reason),
        )

        /**
         * Encode a [LaunchReceipt] to a single-line JSON string. The
         * output ends with a single `\n` so a consumer can `readLine()`
         * it cleanly.
*/
        fun encode(receipt: LaunchReceipt): String {
            val obj: JsonObject = buildJsonObject {
                put("schema", JsonPrimitive(receipt.schema))
                put("runId", JsonPrimitive(receipt.runId))
                put("correlationId", JsonPrimitive(receipt.correlationId))
                put("ownerId", JsonPrimitive(receipt.ownerId))
                put("startedAtMs", JsonPrimitive(receipt.startedAtMs))
                receipt.controlDir?.let { put("controlDir", JsonPrimitive(it)) }
                put("status", JsonPrimitive(encodeStatus(receipt.status)))
            }
            return Json { prettyPrint = false }.encodeToString(JsonObject.serializer(), obj) + "\n"
        }

        private fun encodeStatus(status: LaunchStatus): String = when (status) {
            is LaunchStatus.Launched -> "Launched"
            is LaunchStatus.Refused -> "Refused:${status.reason}"
        }

        /** The status word of a launch that owns itself. */
        private const val LAUNCHED_STATUS: String = "Launched"

        /** The prefix the status of a refused launch carries before its reason. */
        private const val REFUSED_PREFIX: String = "Refused:"

        /**
         * Reads one line of output as a receipt, by the same shape [encode] writes.
         *
         * Three answers, because the child's output holds more than the receipt:
         * [LaunchReceiptDecode.NotAReceipt] for a line that is not JSON, is not
         * an object, or names another schema — the run's own output, to be
         * looked past; [LaunchReceiptDecode.InvalidReceipt] for a line that
         * claims this schema but is not a receipt the producer writes — an
         * unknown status, a missing field, a field of the wrong type, a blank
         * identifier: evidence of nothing, and never a launch; and
         * [LaunchReceiptDecode.Receipt] for the receipt itself.
         *
         * A field is read by its TYPE, not by its text: a number where the
         * producer writes a string, or a string where it writes a number,
         * makes the receipt invalid rather than readable. The format is the
         * one [encode] has always written, so receipts emitted before this
         * reader existed decode exactly as they did.
         */
        internal fun decode(line: String): LaunchReceiptDecode {
            val parsed = try {
                Json.parseToJsonElement(line)
            } catch (_: Exception) {
                return LaunchReceiptDecode.NotAReceipt
            }
            val document = parsed as? JsonObject ?: return LaunchReceiptDecode.NotAReceipt
            if (document.textOrNull("schema") != SCHEMA) return LaunchReceiptDecode.NotAReceipt
            val status = decodeStatus(document) ?: return LaunchReceiptDecode.InvalidReceipt
            val runId = document.textOrNull("runId") ?: return LaunchReceiptDecode.InvalidReceipt
            val correlationId = document.textOrNull("correlationId")
                ?: return LaunchReceiptDecode.InvalidReceipt
            val ownerId = document.textOrNull("ownerId") ?: return LaunchReceiptDecode.InvalidReceipt
            val startedAtMs = document.longOrNull("startedAtMs")
                ?: return LaunchReceiptDecode.InvalidReceipt
            val controlDir: String? = if ("controlDir" !in document) {
                null
            } else {
                document.textOrNull("controlDir") ?: return LaunchReceiptDecode.InvalidReceipt
            }
            if (!identifiersHold(status, runId, correlationId, ownerId)) {
                return LaunchReceiptDecode.InvalidReceipt
            }
            return LaunchReceiptDecode.Receipt(
                LaunchReceipt(
                    schema = SCHEMA,
                    runId = runId,
                    correlationId = correlationId,
                    ownerId = ownerId,
                    startedAtMs = startedAtMs,
                    controlDir = controlDir,
                    status = status,
                ),
            )
        }

        /**
         * Whether the identifiers of a receipt hold for its [status]: a launch
         * names the run, the correlation and the owner it binds, while a
         * refusal names no run and no owner — the producer writes both empty —
         * but still carries the correlation of the request it refused.
         */
        private fun identifiersHold(
            status: LaunchStatus,
            runId: String,
            correlationId: String,
            ownerId: String,
        ): Boolean = when (status) {
            is LaunchStatus.Launched ->
                runId.isNotBlank() && correlationId.isNotBlank() && ownerId.isNotBlank()
            is LaunchStatus.Refused -> correlationId.isNotBlank()
        }

        /**
         * The status [encode] wrote, or null when the document carries none the
         * producer writes: an unknown word, a bare `Refused` with no reason, or
         * a reason that says nothing.
         */
        private fun decodeStatus(document: JsonObject): LaunchStatus? {
            val raw = document.textOrNull("status") ?: return null
            return when {
                raw == LAUNCHED_STATUS -> LaunchStatus.Launched
                raw.startsWith(REFUSED_PREFIX) ->
                    raw.removePrefix(REFUSED_PREFIX)
                        .takeIf { it.isNotBlank() }
                        ?.let { reason -> LaunchStatus.Refused(reason) }
                else -> null
            }
        }

        /** The string [key] holds, or null when it holds none or holds another type. */
        private fun JsonObject.textOrNull(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** The number [key] holds, or null when it holds none or holds another type. */
        private fun JsonObject.longOrNull(key: String): Long? =
            (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    }
}

/**
 * What one line of a child's output is, as a receipt of its launch: not a
 * receipt at all, a receipt that claims the schema but does not hold its
 * shape, or the receipt itself. See [LaunchReceipt.decode].
 */
internal sealed interface LaunchReceiptDecode {

    /** The line is not a receipt of a launch: output to look past. */
    data object NotAReceipt : LaunchReceiptDecode

    /** The line claims the receipt schema but is not a receipt the producer writes. */
    data object InvalidReceipt : LaunchReceiptDecode

    /** The receipt the line carries. */
    data class Receipt(val receipt: LaunchReceipt) : LaunchReceiptDecode
}

/** Status of a launch attempt. [Launched] is success; [Refused] is typed failure. */
@Serializable
sealed interface LaunchStatus {
    @Serializable
    data object Launched : LaunchStatus

    @Serializable
    data class Refused(val reason: String) : LaunchStatus
}
