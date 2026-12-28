package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * The operations about the questions a run waits on: listing them and answering one.
 *
 * These are the implementation behind the facade of [ServiceClient]: the client keeps the public
 * signatures and their documentation, and the reading of each answer lives here, narrowed exactly
 * as a member would narrow it. A question that lacks a mandatory fact is unreadable rather than
 * shown, because showing it would invite an answer that names nothing.
 */
internal object ServiceInputOperations {

    /** The questions of [runId] that are waiting, as [ServiceClient.pendingInputs] documents them. */
    fun pendingInputs(client: ServiceClient, runId: String): ServiceAnswer<List<ServiceInputQuestion>> =
        client.narrowAnswer(client.ask(ServiceRequest.ListInputs(client.schema, runId))) { result ->
            val items = result["inputs"] as? JsonArray
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no inputs")
            val questions = items.map { item ->
                (item as? JsonObject)?.question()
                    ?: return@narrowAnswer ServiceAnswer.Unreadable("a question that cannot be read")
            }
            ServiceAnswer.Answered(questions)
        }

    /** Answers the question [opId] of [runId] as [ServiceClient.answerInput] documents it. */
    fun answerInput(
        client: ServiceClient,
        runId: String,
        opId: String,
        decision: ServiceInputDecision,
        message: String?,
    ): ServiceAnswer<ServiceInputAnswer> =
        client.narrowAnswer(
            client.ask(ServiceRequest.AnswerInput(client.schema, runId, opId, decision, message)),
        ) { result ->
            val answeredRun = result.text("runId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no runId")
            val answeredOp = result.text("opId")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no opId")
            val recorded = result.text("decision")?.let(ServiceInputDecision::ofWord)
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no decision")
            val outcome = result.text("outcome")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no outcome")
            ServiceAnswer.Answered(ServiceInputAnswer(answeredRun, answeredOp, recorded, outcome))
        }
}

/**
 * The question this object describes, or null when it lacks a mandatory fact.
 *
 * The optional facts —the label, the declared submitter and the expiry— are
 * read as absent when they are null or missing. The mandatory ones are not
 * defaulted: a question that cannot say which operation it is cannot be
 * answered, and showing it would invite an answer that names nothing.
 */
private fun JsonObject.question(): ServiceInputQuestion? {
    return ServiceInputQuestion(
        opId = text("opId") ?: return null,
        message = text("message") ?: return null,
        ok = text("ok") ?: return null,
        id = text("id"),
        declaredSubmitter = text("declaredSubmitter"),
        publishedAtMs = number("publishedAtMs") ?: return null,
        expiresAtMs = number("expiresAtMs"),
    )
}
