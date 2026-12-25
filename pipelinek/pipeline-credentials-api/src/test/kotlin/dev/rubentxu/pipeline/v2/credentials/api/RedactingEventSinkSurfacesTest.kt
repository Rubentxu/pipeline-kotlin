package dev.rubentxu.pipeline.v2.credentials.api

import dev.rubentxu.pipeline.v2.domain.CatchErrorBuildResult
import dev.rubentxu.pipeline.v2.domain.FailureKind
import dev.rubentxu.pipeline.v2.events.AgentResolved
import dev.rubentxu.pipeline.v2.events.ArtifactArchiveFailed
import dev.rubentxu.pipeline.v2.events.CatchErrorTriggered
import dev.rubentxu.pipeline.v2.events.CompensationFinished
import dev.rubentxu.pipeline.v2.events.CompilationFinished
import dev.rubentxu.pipeline.v2.events.DirectiveDenied
import dev.rubentxu.pipeline.v2.events.DomainEvent
import dev.rubentxu.pipeline.v2.events.EchoOutputCaptured
import dev.rubentxu.pipeline.v2.events.EventSink
import dev.rubentxu.pipeline.v2.events.GateEvaluated
import dev.rubentxu.pipeline.v2.events.GitCheckoutCompleted
import dev.rubentxu.pipeline.v2.events.GitCheckoutFailed
import dev.rubentxu.pipeline.v2.events.GitCheckoutStarted
import dev.rubentxu.pipeline.v2.events.GitPollChanged
import dev.rubentxu.pipeline.v2.events.HtmlReportFailed
import dev.rubentxu.pipeline.v2.events.HtmlReportSkipped
import dev.rubentxu.pipeline.v2.events.HttpRequestFailed
import dev.rubentxu.pipeline.v2.events.HttpRequestStarted
import dev.rubentxu.pipeline.v2.events.HttpResponseReceived
import dev.rubentxu.pipeline.v2.events.HttpStatusRejected
import dev.rubentxu.pipeline.v2.events.InputAborted
import dev.rubentxu.pipeline.v2.events.InputDenied
import dev.rubentxu.pipeline.v2.events.InputProceed
import dev.rubentxu.pipeline.v2.events.InputRequested
import dev.rubentxu.pipeline.v2.events.LockAcquireFailed
import dev.rubentxu.pipeline.v2.events.LockRequested
import dev.rubentxu.pipeline.v2.events.LockSkipped
import dev.rubentxu.pipeline.v2.events.MilestoneAborted
import dev.rubentxu.pipeline.v2.events.PluginEventEmitted
import dev.rubentxu.pipeline.v2.events.RunFinished
import dev.rubentxu.pipeline.v2.events.SagaTerminal
import dev.rubentxu.pipeline.v2.events.StageMarkedUnstable
import dev.rubentxu.pipeline.v2.events.StageSkipped
import dev.rubentxu.pipeline.v2.events.StashFailed
import dev.rubentxu.pipeline.v2.events.StepFailed
import dev.rubentxu.pipeline.v2.scripting.CacheKey
import dev.rubentxu.pipeline.v2.scripting.ScriptDiagnosticSeverity
import dev.rubentxu.pipeline.v2.scripting.ScriptOrigin
import dev.rubentxu.pipeline.v2.scripting.ScriptingDiagnostic
import java.time.Instant
import kotlin.reflect.KClass
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The census of the free text the record of a run can carry.
 *
 * ## The guarantee
 * A registered secret does not survive in the record of a run. Every surface
 * that can hold a sentence — the content of an echo, the message of a failure,
 * the reason a stage was skipped, the URL of a remote, the detail a provider
 * reported for a compensation, the URI an agent was resolved from — is masked
 * before the event reaches the sink that keeps it.
 *
 * ## Why this is a census and not a sample
 * The list of surfaces is a property of the event taxonomy, not of one step: a
 * kind that is missing from it is a kind whose secret walks into the console
 * and into the record. So the test walks the whole list, one row per kind,
 * and each row says the same thing — the secret is gone and the marker is
 * there.
 *
 * ## Why the check is generic
 * The assertion does not name a field: it looks at the whole event, because
 * the guarantee is about the event and not about one of its properties. The
 * text form of a data class carries every property, so a secret that hid in
 * any of them would show up there.
 *
 * ## What is deliberately NOT here
 * The typed value a step returns to the pipeline is not a surface of this
 * record: it is exact on purpose, and it reaches the pipeline in memory. This
 * census is about what the run KEEPS, not about what the pipeline RECEIVES.
 *
 * ## The non-surfaces, declared and justified
 * Candidates are derived by TYPE: every plain-`String` field of every kind
 * (directly, or as the element of a list) is presumed a surface until it is
 * declared here not to be one, so a new free-text field is caught whatever it
 * is named. The declared non-surfaces, by the reason each name is never prose:
 * identity and correlation (`eventId`, `runId`, `ownerId`, `opId`, `id`,
 * `targetId`, `sagaId`, `actionId`, `compensationId`, `compensationOpId`,
 * `publicationId`) — scrubbing one would break the correlation it exists for;
 * digests and revisions (`sha`, `sha256`, `previousSha`, `newSha`,
 * `planFingerprint`) — hashes, verified by recomputation; names the script
 * itself chooses and other events reference (`stageName`, `stepName`,
 * `stepType`, `branch`, `branchName`, `stageOrStep`, `stepKey`, `name`,
 * `label`, `agentLabel`, `slot`, `resource`, `resourceRef`, `submitter`,
 * `reportName`) — identifiers, not sentences a process wrote; closed tokens
 * (`outcome`, `state`, `stageOutcome`, `action`, `timeoutAction`, `operation`,
 * `method`, `accepted`, `phase`, `policy`, `law`, `format`, `osName`) —
 * vocabulary values, never a sentence; directive and registry vocabulary
 * (`directiveKey`, `requirement`, `registryKind`, `emittedBy`); paths and
 * locations (`scriptPath`, `changelogPath`, `path`, `previousPath`,
 * `restoredTo`, `workspaceRoot`, `reportDir`, `targetPath`); and lists of
 * identifiers (`directiveKeys`, `patterns`, `selectedConditions`,
 * `skippedConditions`, `compensatedActions`, `entryPoints`). Fields nested
 * inside entry lists carry the same identifier classes (paths, digests,
 * names) and are not prose; the one nested prose field is a diagnostic's
 * `message`, which the sink scrubs. A new `String` field that is none of the
 * above is a surface by construction: entering it in the sink and in this
 * census is the price of adding it, which is the point of the census.
 */
class RedactingEventSinkSurfacesTest {

    @Test
    @DisplayName("no free-text surface of the run's record keeps a registered secret")
    fun `no free-text surface keeps a registered secret`() {
        val registry = SecretPatternRegistry()
        registry.addSecretValue(SECRET)

        val leaks = surfaces.mapNotNull { (kind, event) ->
            val sink = CapturingSink()
            RedactingEventSink(sink, registry).append(event)

            val kept = sink.appended.single().toString()
            when {
                kept.contains(SECRET) -> "$kind conserva el secreto registrado"
                !kept.contains(RedactingEventSink.SCRUB_MARKER) -> "$kind no quedó enmascarado"
                else -> null
            }
        }

        // Every offending surface is reported at once: a census that stops at the
        // first failure would hide how wide the gap is.
        assertTrue(
            leaks.isEmpty(),
            "superficies del registro de la corrida sin limpiar: ${leaks.joinToString(", ")}",
        )
    }

    /**
     * The census is held against the domain, not against itself.
     *
     * The kinds with free text are derived from the sealed hierarchy's own
     * descriptors by TYPE: a plain-`String` field (directly, or as a list
     * element) is a candidate surface unless its name is declared a
     * non-surface above, and a diagnostics list whose entries carry a plain
     * `message` is one too. A kind the domain gains tomorrow is therefore
     * compared here by construction, whatever its new field is named:
     * unentered in the sink, entered without a census row, or declared a
     * non-surface without the field existing, any of the three goes red.
     */
    @Test
    @DisplayName("every domain kind with free text is entered in the sink and exercised by the census")
    fun `the scrubbed kinds are exactly the domain kinds with free text`() {
        val domainFreeText = DomainEvent::class.sealedSubclasses
            .filter { kind -> freeTextFieldsOf(kind).isNotEmpty() }
            .toSet()
        val censusKinds = surfaces.map { it.first }.toSet()
        val observed = DomainEvent::class.sealedSubclasses
            .flatMap { stringFieldNamesOf(it) }
            .toSet()

        assertEquals(
            domainFreeText,
            RedactingEventSink.SCRUBBED_KINDS,
            "kinds del dominio con texto libre que el sumidero no enumera (o enumera sin tenerlo)",
        )
        assertEquals(
            domainFreeText.mapNotNull { it.simpleName }.toSet(),
            censusKinds,
            "kinds del dominio con texto libre sin fila en el censo (o con fila sin texto libre)",
        )
        assertTrue(
            observed.containsAll(NON_SURFACE_FIELDS),
            "no-superficies declaradas sin campo en el dominio: ${NON_SURFACE_FIELDS - observed}",
        )
    }

    private fun freeTextFieldsOf(kind: KClass<out DomainEvent>): Set<String> {
        val descriptor = serializer(kind.java).descriptor
        return (0 until descriptor.elementsCount)
            .filter { index ->
                val name = descriptor.getElementName(index)
                val element = descriptor.getElementDescriptor(index)
                (name == DIAGNOSTICS_FIELD && diagnosticsCarryMessage(element)) ||
                    (name !in NON_SURFACE_FIELDS && isStringShaped(element))
            }
            .map { descriptor.getElementName(it) }
            .toSet()
    }

    private fun stringFieldNamesOf(kind: KClass<out DomainEvent>): Set<String> {
        val descriptor = serializer(kind.java).descriptor
        return (0 until descriptor.elementsCount)
            .filter { isStringShaped(descriptor.getElementDescriptor(it)) }
            .map { descriptor.getElementName(it) }
            .toSet()
    }

    /** A field whose type is `String` (however nullable), or a list of those. */
    private fun isStringShaped(element: SerialDescriptor): Boolean =
        isPlainString(element) ||
            (element.kind == StructureKind.LIST && element.elementsCount > 0 &&
                isPlainString(element.getElementDescriptor(0)))

    /**
     * Whether a descriptor is a plain string: enums, instants and paths also
     * serialize as primitive strings, so the serial name tells them apart.
     */
    private fun isPlainString(element: SerialDescriptor): Boolean =
        element.kind == PrimitiveKind.STRING &&
            (element.serialName == STRING_SERIAL_NAME ||
                element.serialName == NULLABLE_STRING_SERIAL_NAME ||
                element.serialName.endsWith(NULLABLE_STRING_WIRE_SUFFIX))

    private fun diagnosticsCarryMessage(element: SerialDescriptor): Boolean {
        if (element.kind != StructureKind.LIST || element.elementsCount == 0) return false
        val entry = element.getElementDescriptor(0)
        return (0 until entry.elementsCount).any { index ->
            entry.getElementName(index) == "message" && isPlainString(entry.getElementDescriptor(index))
        }
    }

    private companion object {
        const val SECRET = "fixture-secret-value"
        const val STRING_SERIAL_NAME = "kotlin.String"
        const val NULLABLE_STRING_SERIAL_NAME = "kotlin.String?"
        const val NULLABLE_STRING_WIRE_SUFFIX = "OptionalString?"
        const val DIAGNOSTICS_FIELD = "diagnostics"

        /**
         * The plain-`String` field names declared not to be surfaces, with the
         * reason for each group in the class KDoc. Every other plain-`String`
         * field of every kind is a presumed surface, so a name absent from
         * this set cannot enter the taxonomy unscrubbed.
         */
        val NON_SURFACE_FIELDS: Set<String> = setOf(
            // identity and correlation, then digests and revisions
            "eventId", "runId", "ownerId", "opId", "id", "targetId", "sagaId", "actionId", "compensationId",
            "compensationOpId", "publicationId", "sha", "sha256", "previousSha", "newSha", "planFingerprint",
            // names the script chooses and other events reference
            "stageName", "stepName", "stepType", "branch", "branchName", "stageOrStep", "stepKey", "name",
            "label", "agentLabel", "slot", "resource", "resourceRef", "submitter", "reportName",
            // closed tokens, then directive and registry vocabulary
            "outcome", "state", "stageOutcome", "action", "timeoutAction", "operation", "method", "accepted",
            "phase", "policy", "law", "format", "osName", "directiveKey", "requirement", "registryKind",
            "emittedBy",
            // paths and locations, then lists of identifiers
            "scriptPath", "changelogPath", "path", "previousPath", "restoredTo", "workspaceRoot", "reportDir",
            "targetPath", "directiveKeys", "patterns", "selectedConditions", "skippedConditions",
            "compensatedActions", "entryPoints",
        )
        const val EVENT_ID = "e-1"
        const val RUN_ID = "run-redaction-census"
        val NOW: Instant = Instant.EPOCH

        /**
         * One row per kind of the taxonomy that carries free text, with the secret
         * sitting in that free text and nowhere else.
         */
        @Suppress("DEPRECATION") // AgentResolved has no producer but is part of the sealed hierarchy.
        val surfaces: List<Pair<String, DomainEvent>> = listOf(
            "AgentResolved" to AgentResolved(
                EVENT_ID, RUN_ID, 0L, NOW, "agent", remoteUri = SECRET,
            ),
            "ArtifactArchiveFailed" to ArtifactArchiveFailed(
                EVENT_ID, RUN_ID, 0L, NOW, reason = SECRET,
            ),
            "CatchErrorTriggered" to CatchErrorTriggered(
                EVENT_ID, RUN_ID, 0L, NOW, "stage", null, CatchErrorBuildResult.Success, message = SECRET,
            ),
            "CompensationFinished" to CompensationFinished(
                EVENT_ID, RUN_ID, 0L, NOW, "saga", "action", "compensation", "slot", "FAILED", detail = SECRET,
            ),
            "CompilationFinished" to CompilationFinished(
                EVENT_ID, RUN_ID, 0L, NOW, CacheKey("k", CacheKey.V1),
                listOf(ScriptingDiagnostic(ScriptDiagnosticSeverity.ERROR, SECRET, 1, 1, "p.pipeline.kts")),
                ScriptOrigin.COMPILED,
            ),
            "DirectiveDenied" to DirectiveDenied(
                EVENT_ID, RUN_ID, 0L, NOW, 0, "stage", "key", reason = SECRET,
            ),
            "EchoOutputCaptured" to EchoOutputCaptured(
                EVENT_ID, RUN_ID, 0L, NOW, 0, content = SECRET,
            ),
            "GateEvaluated" to GateEvaluated(
                EVENT_ID, RUN_ID, 0L, NOW, 0, "stage", listOf("key"), true, reason = SECRET,
            ),
            "GitCheckoutCompleted" to GitCheckoutCompleted(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, "branch", "sha", "changelog.md", 0L,
            ),
            "GitCheckoutFailed" to GitCheckoutFailed(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, "branch", reason = SECRET, 1,
            ),
            "GitCheckoutStarted" to GitCheckoutStarted(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, "branch", null,
            ),
            "GitPollChanged" to GitPollChanged(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, "branch", null, "sha",
            ),
            "HtmlReportFailed" to HtmlReportFailed(
                EVENT_ID, RUN_ID, 0L, NOW, "stage", "report", "dir", FailureKind.INFRASTRUCTURE, reason = SECRET,
            ),
            "HtmlReportSkipped" to HtmlReportSkipped(
                EVENT_ID, RUN_ID, 0L, NOW, "stage", "report", "dir", reason = SECRET,
            ),
            "HttpRequestFailed" to HttpRequestFailed(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, reason = SECRET,
            ),
            "HttpRequestStarted" to HttpRequestStarted(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, "GET", 0,
            ),
            "HttpResponseReceived" to HttpResponseReceived(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, 200, 0L,
            ),
            "HttpStatusRejected" to HttpStatusRejected(
                EVENT_ID, RUN_ID, 0L, NOW, url = SECRET, 500, "2xx",
            ),
            "InputAborted" to InputAborted(
                EVENT_ID, RUN_ID, 0L, NOW, "human", message = SECRET,
            ),
            "InputDenied" to InputDenied(
                EVENT_ID, RUN_ID, 0L, NOW, reason = SECRET,
            ),
            "InputProceed" to InputProceed(
                EVENT_ID, RUN_ID, 0L, NOW, "human", message = SECRET,
            ),
            "InputRequested" to InputRequested(
                EVENT_ID, RUN_ID, 0L, NOW, message = SECRET, null, null,
            ),
            "LockAcquireFailed" to LockAcquireFailed(
                EVENT_ID, RUN_ID, 0L, NOW, "resource", reason = SECRET,
            ),
            "LockRequested" to LockRequested(
                EVENT_ID, RUN_ID, 0L, NOW, "resource", reason = SECRET, false,
            ),
            "LockSkipped" to LockSkipped(
                EVENT_ID, RUN_ID, 0L, NOW, "resource", reason = SECRET,
            ),
            "MilestoneAborted" to MilestoneAborted(
                EVENT_ID, RUN_ID, 0L, NOW, 0, reason = SECRET,
            ),
            "PluginEventEmitted" to PluginEventEmitted(
                EVENT_ID, RUN_ID, 0L, NOW, "acme.validated", 1, SECRET, "acme",
            ),
            "RunFinished" to RunFinished(
                EVENT_ID, RUN_ID, 0L, NOW, "SUCCESS",
                listOf(ScriptingDiagnostic(ScriptDiagnosticSeverity.WARNING, SECRET, 1, 1, "p.pipeline.kts")),
            ),
            "SagaTerminal" to SagaTerminal(
                EVENT_ID, RUN_ID, 0L, NOW, "saga", "COMPENSATED", reason = SECRET, emptyList(),
            ),
            "StageMarkedUnstable" to StageMarkedUnstable(
                EVENT_ID, RUN_ID, 0L, NOW, "stage", message = SECRET,
            ),
            "StageSkipped" to StageSkipped(
                EVENT_ID, RUN_ID, 0L, NOW, 0, "stage", reason = SECRET,
            ),
            "StashFailed" to StashFailed(
                EVENT_ID, RUN_ID, 0L, NOW, "stage", "name", "stash", reason = SECRET,
            ),
            "StepFailed" to StepFailed(
                EVENT_ID, RUN_ID, 0L, NOW, null, 0, "step", "type", FailureKind.SCRIPT, message = SECRET,
            ),
        )
    }

    /** The sink that keeps what the redactor let through. */
    private class CapturingSink : EventSink {
        val appended = mutableListOf<DomainEvent>()

        override fun append(event: DomainEvent) {
            appended += event
        }

        override fun eventsFor(runId: String): Sequence<DomainEvent> = appended.asSequence()
    }
}
