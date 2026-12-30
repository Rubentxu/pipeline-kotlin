package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOperand
import dev.rubentxu.pipeline.v2.domain.ParameterOperator
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The conditional rules a declaration carries, read back as data.
 *
 * ## The guarantee
 *
 * `activeIf` says when a parameter is part of the run and `requiredIf` says when its
 * obligation holds; attaching either one neither moves the parameter in the declaration
 * nor rewrites the other. A conditional default is refused over a written default —
 * the empty text and `false` are written defaults — and an option question keeps the
 * dependencies it names, in the order it names them, typed as the declaration types
 * the parameters they name.
 *
 * ## Why the instrument is this cheap
 *
 * A declaration is plain data, so the rows declare through the same `pipeline { }`
 * spelling an author writes and read the plan back: what the author writes, and what
 * the run receives. No infrastructure stands between the two, so a row that goes red
 * names the declaration rule that broke and nothing else.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FormConditionsTest {

    @Test
    fun `activeIf and requiredIf attach as data and keep the declaration order`() {
        val spec = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("token", required = false)
                string("region", required = false)
                activeIf("token") { field("mode") isEqualTo text("advanced") }
                requiredIf("token") { field("mode") isEqualTo text("secure") }
            }
        }

        assertEquals(listOf("mode", "token", "region"), spec.parameters.map { it.name })
        val token = spec.parameters[1]
        assertEquals(
            ParameterCondition.Comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("advanced"),
            ),
            token.activeIf,
        )
        assertEquals(
            ParameterCondition.Comparison(
                ParameterOperand.Field("mode"),
                ParameterOperator.EQUALS,
                ParameterOperand.Literal("secure"),
            ),
            token.requiredIf,
        )
        assertNull(spec.parameters[0].activeIf)
        assertNull(spec.parameters[0].requiredIf)
        assertNull(spec.parameters[2].activeIf)
        assertNull(spec.parameters[2].requiredIf)
    }

    @Test
    fun `both conditions can be declared on the same parameter in either order`() {
        val requiredFirst = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("token", required = false)
                requiredIf("token") { field("mode") isEqualTo text("secure") }
                activeIf("token") { field("mode") isEqualTo text("advanced") }
            }
        }
        val activeFirst = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("token", required = false)
                activeIf("token") { field("mode") isEqualTo text("advanced") }
                requiredIf("token") { field("mode") isEqualTo text("secure") }
            }
        }

        assertEquals(requiredFirst.parameters, activeFirst.parameters)
    }

    @Test
    fun `a condition on a parameter nobody declares is refused by name`() {
        val activeFailure = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("token", required = false)
                    activeIf("ghost") { field("token") isEqualTo text("x") }
                }
            }
        }
        val requiredFailure = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("token", required = false)
                    requiredIf("ghost") { field("token") isEqualTo text("x") }
                }
            }
        }

        assertEquals("the parameter 'ghost' is not declared by this pipeline", activeFailure.message)
        assertEquals("the parameter 'ghost' is not declared by this pipeline", requiredFailure.message)
    }

    @Test
    fun `the condition keeps the order of the comparisons it carries`() {
        val spec = pipeline {
            parameters {
                string("a", required = false)
                string("b", required = false)
                string("token", required = false)
                requiredIf("token") {
                    allOf(
                        field("b") isEqualTo text("1"),
                        field("a") isEqualTo text("2"),
                    )
                }
            }
        }

        assertEquals(
            ParameterCondition.All(
                listOf(
                    ParameterCondition.Comparison(
                        ParameterOperand.Field("b"),
                        ParameterOperator.EQUALS,
                        ParameterOperand.Literal("1"),
                    ),
                    ParameterCondition.Comparison(
                        ParameterOperand.Field("a"),
                        ParameterOperator.EQUALS,
                        ParameterOperand.Literal("2"),
                    ),
                ),
            ),
            spec.parameters[2].requiredIf,
        )
    }

    @Test
    fun `a conditional default chooses between the two written defaults`() {
        val spec = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("timeout", required = false)
                defaultWhen("timeout") {
                    condition { field("mode") isEqualTo text("fast") }
                    whenTrue("30")
                    whenFalse("60")
                }
            }
        }

        assertEquals(
            ParameterDefault.Conditional(
                ParameterCondition.Comparison(
                    ParameterOperand.Field("mode"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("fast"),
                ),
                ParameterDefault.Text("30"),
                ParameterDefault.Text("60"),
            ),
            spec.parameters[1].defaultValue,
        )
    }

    @Test
    fun `a conditional default without a false branch leaves the parameter absent there`() {
        val spec = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("timeout", required = false)
                defaultWhen("timeout") {
                    condition { field("mode") isEqualTo text("fast") }
                    whenTrue("")
                }
            }
        }

        assertEquals(
            ParameterDefault.Conditional(
                ParameterCondition.Comparison(
                    ParameterOperand.Field("mode"),
                    ParameterOperator.EQUALS,
                    ParameterOperand.Literal("fast"),
                ),
                ParameterDefault.Text(""),
                ParameterDefault.Absent,
            ),
            spec.parameters[1].defaultValue,
        )
    }

    @Test
    fun `a written empty text refuses a conditional default`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("mode", defaultValue = "fast")
                    string("timeout", defaultValue = "")
                    defaultWhen("timeout") {
                        condition { field("mode") isEqualTo text("fast") }
                        whenTrue("30")
                    }
                }
            }
        }

        assertEquals(
            "the parameter 'timeout' already declares a default and cannot declare a conditional one",
            failure.message,
        )
    }

    @Test
    fun `a written false refuses a conditional default`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("mode", defaultValue = "fast")
                    boolean("dryRun", defaultValue = false)
                    defaultWhen("dryRun") {
                        condition { field("mode") isEqualTo text("fast") }
                        whenTrue(true)
                        whenFalse(false)
                    }
                }
            }
        }

        assertEquals(
            "the parameter 'dryRun' already declares a default and cannot declare a conditional one",
            failure.message,
        )
    }

    @Test
    fun `a conditional default on a parameter nobody declares is refused by name`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("mode", defaultValue = "fast")
                    defaultWhen("ghost") {
                        condition { field("mode") isEqualTo text("fast") }
                        whenTrue("30")
                    }
                }
            }
        }

        assertEquals("the parameter 'ghost' is not declared by this pipeline", failure.message)
    }

    @Test
    fun `the option dependencies keep the written order and take the declared types`() {
        val spec = pipeline {
            parameters {
                string("repo")
                boolean("secure")
                dynamic("branch", providerId = "git-repository") {
                    dependsOn("secure")
                    dependsOn("repo")
                }
            }
        }

        assertEquals(
            ParameterOptionSource(
                providerId = "git-repository",
                dependencies = listOf(
                    OptionDependency("secure", RunInputs.TYPE_BOOLEAN),
                    OptionDependency("repo", RunInputs.TYPE_STRING),
                ),
            ),
            spec.parameters[2].options,
        )
    }

    @Test
    fun `a dependency nobody declares is refused while the script is built`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    dynamic("branch", providerId = "git-repository") {
                        dependsOn("ghost")
                    }
                }
            }
        }

        assertEquals(
            "the options of the parameter 'branch' depend on the parameter 'ghost', " +
                "which the declaration does not declare",
            failure.message,
        )
    }

    @Test
    fun `a dynamic parameter without dependencies declares none`() {
        val spec = pipeline {
            parameters {
                dynamic("branch", providerId = "git-repository")
            }
        }

        assertEquals(
            ParameterOptionSource(providerId = "git-repository"),
            spec.parameters.single().options,
        )
    }
}
