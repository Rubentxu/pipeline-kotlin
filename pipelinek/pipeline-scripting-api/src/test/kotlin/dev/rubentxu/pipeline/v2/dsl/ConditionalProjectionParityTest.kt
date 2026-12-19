package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The parity between the projected schema and the engine that applies the declaration.
 *
 * ## The guarantee under trial
 *
 * The schema and the engine answer ONE question about a submission: is it admissible? The
 * schema is a REPRESENTATION of the declaration, and a representation that refuses a
 * submission the engine accepts is a contract that lies about the contract.
 *
 * The guarantee is stated in the direction that can be absolute: the schema NEVER refuses a
 * submission the engine accepts. When the rule the engine applies can be carried by the
 * standard vocabulary, the two decide the SAME thing, and the rows of the review say so one
 * by one. When it cannot be carried, the schema is WEAKER — it accepts a submission the
 * engine refuses — and the rule travels declared under the product keyword instead.
 *
 * ## The coverage of the grid
 *
 * The grid carries ONE declaration per FORM of condition, because a form nobody exercises is
 * a form the guarantee does not cover: a plain comparison, a comparison that says the value
 * DIFFERS, a conjunction, a disjunction and a negation, stated in the obligation and in the
 * activity, and a condition that cannot be carried at all. Every form is projected with the
 * keywords the evaluator of the schema reads — `if`, `then`, `else`, `allOf`, `anyOf`,
 * `required`, `properties` with `const`, and `not` — and the evaluator reads every one of
 * them as the 2020-12 dialect defines it, the `not` of a negated comparison where the
 * dialect puts it: NESTED in the property it constrains.
 */
class ConditionalProjectionParityTest {

    @Test
    fun `the schema never refuses a submission the engine accepts`() {
        for (declaration in ConditionalParityDeclarations.all()) {
            val document = ParameterDescription.of(declaration)
            for (submission in ConditionalParityDeclarations.submissionsOf(declaration)) {
                if (RunInputs.of(declaration, submission) !is RunInputsOutcome.Accepted) continue
                assertTrue(
                    ConditionalSchemaDecision.accepts(document, submission),
                    "the schema refuses a submission the engine accepts: $submission",
                )
            }
        }
    }

    @Test
    fun `the rows of the review decide the same in the schema and in the engine`() {
        for (row in rows()) {
            val document = ParameterDescription.of(row.declaration)
            val schema = ConditionalSchemaDecision.accepts(document, row.submission)
            val engine = RunInputs.of(row.declaration, row.submission)
            when (row.decision) {
                Decision.BOTH_ACCEPT -> {
                    assertTrue(
                        engine is RunInputsOutcome.Accepted,
                        "${row.name}: the engine refused a submission it accepts",
                    )
                    assertTrue(schema, "${row.name}: the schema refused what the engine accepts")
                }

                Decision.BOTH_REFUSE -> {
                    assertTrue(
                        engine is RunInputsOutcome.Refused,
                        "${row.name}: the engine accepted a submission it refuses",
                    )
                    assertFalse(schema, "${row.name}: the schema accepted what the engine refuses")
                }

                Decision.SCHEMA_ACCEPTS_WHILE_ENGINE_REFUSES -> {
                    assertTrue(
                        engine is RunInputsOutcome.Refused,
                        "${row.name}: the engine accepted a submission it refuses",
                    )
                    assertTrue(
                        schema,
                        "${row.name}: the schema refused a rule it cannot carry",
                    )
                }
            }
        }
    }

    /**
     * The rows the review measured, one by one.
     *
     * Every row states the decision BOTH sides have to take, so a row cannot pass by saying
     * nothing about the case it names.
     */
    private fun rows(): List<Row> =
        obligationRows() + alternativeRows() + negatedComparisonRows() + activityRows()

    /**
     * The rows of the declarations whose obligation is a plain comparison.
     */
    private fun obligationRows(): List<Row> {
        val both = ConditionalParityDeclarations.bothConditions()
        val mixed = ConditionalParityDeclarations.mixedConditions()
        val obligation = ConditionalParityDeclarations.conditionalObligationOnly()
        val inactive = ConditionalParityDeclarations.obligationOverAnInactiveParameter()
        return listOf(
            Row(
                "the parameter is part of no branch",
                both,
                emptyMap(),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the mode is in the active branch and the parameter is omitted",
                both,
                mapOf("mode" to "advanced"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the mode is in the obligated branch and the parameter is omitted",
                both,
                mapOf("mode" to "secure"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the mode is out of every branch and the parameter is omitted",
                both,
                mapOf("mode" to "fast"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the mode is in the active branch and the parameter is delivered",
                both,
                mapOf("mode" to "advanced", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the parameter is delivered for a parameter that is not part of the run",
                both,
                mapOf("mode" to "secure", "token" to "x"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the activity cannot be carried and the parameter is omitted",
                mixed,
                mapOf("mode" to "secure"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the activity cannot be carried and the parameter is delivered",
                mixed,
                mapOf("mode" to "secure", "token" to "x"),
                Decision.SCHEMA_ACCEPTS_WHILE_ENGINE_REFUSES,
            ),
            Row(
                "the activity cannot be carried and the obligation holds",
                mixed,
                mapOf("mode" to "secure", "gate" to "on"),
                Decision.SCHEMA_ACCEPTS_WHILE_ENGINE_REFUSES,
            ),
            Row(
                "the conditional obligation holds and the parameter is omitted",
                obligation,
                mapOf("mode" to "secure"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the conditional obligation does not hold and the parameter is omitted",
                obligation,
                mapOf("mode" to "simple"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the parameter the obligation reads is not part of the run and is not delivered",
                inactive,
                mapOf("mode" to "closed"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the parameter the obligation reads is not part of the run and is delivered",
                inactive,
                mapOf("mode" to "closed", "gate" to "x"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the obligation holds and the parameter is omitted",
                inactive,
                mapOf("mode" to "open", "gate" to "x"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the obligation holds and the parameter is delivered",
                inactive,
                mapOf("mode" to "open", "gate" to "x", "token" to "y"),
                Decision.BOTH_ACCEPT,
            ),
        )
    }

    /**
     * The rows of the declarations whose obligation is a disjunction, a conjunction or a
     * negation.
     */
    private fun alternativeRows(): List<Row> {
        val alternative = ConditionalParityDeclarations.alternativeObligation()
        val conjunction = ConditionalParityDeclarations.conjunctionObligation()
        val negated = ConditionalParityDeclarations.negatedObligation()
        return listOf(
            Row(
                "the disjunction holds and the parameter is omitted",
                alternative,
                mapOf("mode" to "a"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the other branch of the disjunction holds and the parameter is omitted",
                alternative,
                mapOf("mode" to "b"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the disjunction does not hold and the parameter is omitted",
                alternative,
                mapOf("mode" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the disjunction holds and the parameter is delivered",
                alternative,
                mapOf("mode" to "a", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the conjunction holds and the parameter is omitted",
                conjunction,
                mapOf("mode" to "a", "flag" to "y"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "one branch of the conjunction does not hold and the parameter is omitted",
                conjunction,
                mapOf("mode" to "a", "flag" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the other branch of the conjunction does not hold and the parameter is omitted",
                conjunction,
                mapOf("mode" to "x", "flag" to "y"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the conjunction holds and the parameter is delivered",
                conjunction,
                mapOf("mode" to "a", "flag" to "y", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the negation holds over an absent parameter and the parameter is omitted",
                negated,
                emptyMap(),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the negation does not hold and the parameter is omitted",
                negated,
                mapOf("mode" to "a"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the negation holds and the parameter is omitted",
                negated,
                mapOf("mode" to "x"),
                Decision.BOTH_REFUSE,
            ),
        )
    }

    /**
     * The rows of the declarations whose obligation is a comparison that says the value
     * DIFFERS.
     *
     * The rows speak about the DECISION both sides take and not about the text either of them
     * writes: the negated comparison is carried as a `not` nested in the property it
     * constrains, and a row that pinned that text would pin one spelling of it instead of
     * the agreement the projection and the engine owe.
     */
    private fun negatedComparisonRows(): List<Row> {
        val negated = ConditionalParityDeclarations.negatedComparisonObligation()
        return listOf(
            Row(
                "the negated comparison holds and the parameter is omitted",
                negated,
                mapOf("mode" to "x"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the negated comparison does not hold and the parameter is omitted",
                negated,
                mapOf("mode" to "a"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the negated comparison holds and the parameter is delivered",
                negated,
                mapOf("mode" to "x", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the negated comparison does not hold and the parameter is delivered",
                negated,
                mapOf("mode" to "a", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the parameter the negated comparison reads is absent and the parameter is omitted",
                negated,
                emptyMap(),
                Decision.BOTH_ACCEPT,
            ),
        )
    }

    /**
     * The rows of the declarations whose ACTIVITY is a disjunction or a conjunction.
     */
    private fun activityRows(): List<Row> {
        val alternative = ConditionalParityDeclarations.alternativeActivity()
        val conjunction = ConditionalParityDeclarations.conjunctionActivity()
        return listOf(
            Row(
                "the disjunction of the activity holds and the parameter is delivered",
                alternative,
                mapOf("mode" to "a", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the disjunction of the activity does not hold and the parameter is delivered",
                alternative,
                mapOf("mode" to "x", "token" to "x"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the disjunction of the activity does not hold and the parameter is omitted",
                alternative,
                mapOf("mode" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the conjunction of the activity holds and the parameter is delivered",
                conjunction,
                mapOf("mode" to "x", "flag" to "y", "token" to "x"),
                Decision.BOTH_ACCEPT,
            ),
            Row(
                "the negation of the conjunction of the activity does not hold",
                conjunction,
                mapOf("mode" to "a", "flag" to "y", "token" to "x"),
                Decision.BOTH_REFUSE,
            ),
            Row(
                "the conjunction of the activity does not hold and the parameter is delivered",
                conjunction,
                mapOf("mode" to "x", "flag" to "x", "token" to "x"),
                Decision.BOTH_REFUSE,
            ),
        )
    }

    /**
     * One row of the parity: a declaration, a delivery and the decision both sides take.
     */
    private data class Row(
        val name: String,
        val declaration: List<ParameterSpec>,
        val submission: Map<String, String>,
        val decision: Decision,
    )

    /**
     * The decision the schema and the engine take about a row.
     */
    private enum class Decision {
        /** Both accept the delivery. */
        BOTH_ACCEPT,

        /** Both refuse the delivery. */
        BOTH_REFUSE,

        /** The engine refuses it and the schema accepts it, because the rule cannot be carried. */
        SCHEMA_ACCEPTS_WHILE_ENGINE_REFUSES,
    }
}
