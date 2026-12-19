package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The declarations the parity grid speaks about.
 *
 * ## Why there is one per FORM of condition
 *
 * Because the guarantee is about the FORM the projection carries: a plain comparison, a
 * comparison that says the value DIFFERS, a conjunction, a disjunction and a negation are
 * five different shapes of JSON Schema, and a grid that carries one of them leaves the other
 * four unmeasured. Every declaration below states one of them, in the obligation or in the
 * activity, and every one of them is projected with the keywords the evaluator of the schema
 * has to read.
 */
internal object ConditionalParityDeclarations {

    /**
     * A declaration whose parameter carries BOTH conditions, and both of them can be carried.
     */
    fun bothConditions(): List<ParameterSpec> = pipeline {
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
    fun mixedConditions(): List<ParameterSpec> = pipeline {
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
    fun conditionalObligationOnly(): List<ParameterSpec> = pipeline {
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
    fun obligationOverAnInactiveParameter(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("gate", required = false)
            string("token", required = true)
            activeIf("gate") { field("mode") isEqualTo text("open") }
            requiredIf("token") { field("gate") isEqualTo text("x") }
        }
    }.parameters

    /**
     * A declaration whose conditional obligation is a DISJUNCTION.
     */
    fun alternativeObligation(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("token", required = true)
            requiredIf("token") {
                anyOf(field("mode") isEqualTo text("a"), field("mode") isEqualTo text("b"))
            }
        }
    }.parameters

    /**
     * A declaration whose conditional obligation is a CONJUNCTION.
     */
    fun conjunctionObligation(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("flag", required = false)
            string("token", required = true)
            requiredIf("token") {
                allOf(field("mode") isEqualTo text("a"), field("flag") isEqualTo text("y"))
            }
        }
    }.parameters

    /**
     * A declaration whose conditional obligation is a NEGATION.
     */
    fun negatedObligation(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("token", required = true)
            requiredIf("token") { not(field("mode") isEqualTo text("a")) }
        }
    }.parameters

    /**
     * A declaration whose conditional obligation is a comparison that says the value DIFFERS.
     *
     * The negated comparison is a FORM of its own and not a spelling of the negation: the
     * projection carries it as a `not` NESTED in the property it constrains, while the
     * negation of an equality is carried as a `not` around the whole condition. A grid
     * that carried only the second one would never read the branch of the first.
     */
    fun negatedComparisonObligation(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("token", required = true)
            requiredIf("token") { field("mode") isNotEqualTo text("a") }
        }
    }.parameters

    /**
     * A declaration whose activity is a DISJUNCTION.
     */
    fun alternativeActivity(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("token", required = false)
            activeIf("token") {
                anyOf(field("mode") isEqualTo text("a"), field("mode") isEqualTo text("b"))
            }
        }
    }.parameters

    /**
     * A declaration whose activity is a CONJUNCTION that carries a negation.
     */
    fun conjunctionActivity(): List<ParameterSpec> = pipeline {
        parameters {
            string("mode", required = false)
            string("flag", required = false)
            string("token", required = false)
            activeIf("token") {
                allOf(not(field("mode") isEqualTo text("a")), field("flag") isEqualTo text("y"))
            }
        }
    }.parameters

    /**
     * Every declaration of the grid.
     */
    fun all(): List<List<ParameterSpec>> = listOf(
        bothConditions(),
        mixedConditions(),
        conditionalObligationOnly(),
        obligationOverAnInactiveParameter(),
        alternativeObligation(),
        conjunctionObligation(),
        negatedObligation(),
        negatedComparisonObligation(),
        alternativeActivity(),
        conjunctionActivity(),
    )

    /**
     * Every delivery the parameters of the declaration can carry.
     *
     * The values are the ones the declaration names, so the grid covers every branch a
     * condition can open and not a text that opens none.
     */
    fun submissionsOf(declaration: List<ParameterSpec>): List<Map<String, String>> {
        val values = ConditionalParityValues.of(declaration)
        var submissions = listOf(emptyMap<String, String>())
        for (spec in declaration) {
            val next = mutableListOf<Map<String, String>>()
            for (submission in submissions) {
                next.add(submission)
                for (value in values) {
                    if (value != null) next.add(submission + (spec.name to value))
                }
            }
            submissions = next
        }
        return submissions
    }
}
