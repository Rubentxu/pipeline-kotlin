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
 */
class ConditionalProjectionParityTest {

    @Test
    fun `the schema never refuses a submission the engine accepts`() {
        for (declaration in declarations()) {
            val document = ParameterDescription.of(declaration)
            for (submission in submissionsOf(declaration)) {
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
     * The declarations the parity speaks about.
     *
     * The first one carries BOTH conditions and both of them can be carried; the second one
     * carries a condition that cannot be carried, because it reads a parameter that declares
     * a default; the third one carries only the conditional obligation.
     */
    private fun declarations(): List<List<ParameterSpec>> = listOf(
        bothConditions(),
        mixedConditions(),
        conditionalObligationOnly(),
        obligationOverAnInactiveParameter(),
    )

    /**
     * The rows the review measured, one by one.
     */
    private fun rows(): List<Row> {
        val both = bothConditions()
        val mixed = mixedConditions()
        val obligation = conditionalObligationOnly()
        val inactive = obligationOverAnInactiveParameter()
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
     * A declaration whose parameter carries BOTH conditions, and both of them can be carried.
     */
    private fun bothConditions(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("token", required = true)
            requiredIf("token") { field("mode") isEqualTo text("secure") }
            activeIf("token") { field("mode") isEqualTo text("advanced") }
        }
    }.parameters

    /**
     * A declaration whose parameter carries a condition that CANNOT be carried, because it
     * reads a parameter that declares a default.
     */
    private fun mixedConditions(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("gate", required = false, defaultValue = "off")
            string("token", required = true)
            requiredIf("token") { field("mode") isEqualTo text("secure") }
            activeIf("token") { field("gate") isEqualTo text("on") }
        }
    }.parameters

    /**
     * A declaration whose parameter carries only the conditional obligation.
     */
    private fun conditionalObligationOnly(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("token", required = true)
            requiredIf("token") { field("mode") isEqualTo text("secure") }
        }
    }.parameters

    /**
     * A declaration whose conditional obligation reads a parameter that may be NOT part of the
     * run.
     *
     * The engine evaluates the condition over the effective values, and a parameter that is
     * not part of the run carries none; the standard vocabulary reaches that zone through the
     * else of the activity, which says that a parameter that is not part of the run may not
     * be delivered.
     */
    private fun obligationOverAnInactiveParameter(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("gate", required = false)
            string("token", required = true)
            activeIf("gate") { field("mode") isEqualTo text("open") }
            requiredIf("token") { field("gate") isEqualTo text("x") }
        }
    }.parameters

    /**
     * Every submission the parameters of the declaration can carry.
     */
    private fun submissionsOf(declaration: List<ParameterSpec>): List<Map<String, String>> {
        val values = declaration.associate { spec ->
            spec.name to listOf<String?>(null, "x", "advanced", "secure", "fast", "on", "off")
        }
        var submissions = listOf(emptyMap<String, String>())
        for (spec in declaration) {
            val next = mutableListOf<Map<String, String>>()
            for (submission in submissions) {
                for (value in values.getValue(spec.name)) {
                    next.add(if (value == null) submission else submission + (spec.name to value))
                }
            }
            submissions = next
        }
        return submissions
    }

    /**
     * One row of the parity: a declaration, a submission and the decision both sides take.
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
        /** Both accept the submission. */
        BOTH_ACCEPT,

        /** Both refuse the submission. */
        BOTH_REFUSE,

        /** The engine refuses it and the schema accepts it, because the rule cannot be carried. */
        SCHEMA_ACCEPTS_WHILE_ENGINE_REFUSES,
    }
}
