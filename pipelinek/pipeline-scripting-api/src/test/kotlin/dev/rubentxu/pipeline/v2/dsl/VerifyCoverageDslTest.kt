package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.PluginStepId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The declaration law of the coverage verification façade.
 *
 * The producer's declaration is explicit — report path, scope kind and name, and the
 * percent floor travel in the payload under the core verification key, and nothing is
 * inferred from a file name — the scope pair is written whole, and the façade is the
 * same payload at stage level and inside a body, so the compiler lowers one
 * declaration and not two. A declaration that breaks the scope or floor law is refused
 * where it is written, with the runtime decoder's own reasons.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class VerifyCoverageDslTest {

    private val verificationKey: PluginStepId = PluginStepId("core.coverage.verify")

    @Test
    fun `the facade declares the core verification step with the producers explicit scope and floor`() {
        val stage = StageScope("coverage")
        stage.verifyCoverage(
            report = "target/site/jacoco/jacoco.xml",
            scopeKind = "package",
            scopeName = "com/example/alpha",
            minPercent = 80,
        )

        val declared = assertInstanceOf(StepSpec.RegistryStepSpec::class.java, stage.steps().single())
        assertEquals(verificationKey, declared.stepKey)
        assertEquals("dsl-v1", declared.schemaVersion)
        assertTrue(
            declared.encodedInput.value.contains("\"report\":\"target/site/jacoco/jacoco.xml\"") &&
                declared.encodedInput.value.contains("\"scopeKind\":\"package\"") &&
                declared.encodedInput.value.contains("\"scopeName\":\"com/example/alpha\"") &&
                declared.encodedInput.value.contains("\"minPercent\":80"),
            "the declaration must carry what the producer stated, got: ${declared.encodedInput.value}",
        )
    }

    @Test
    fun `the default declaration judges the report scope and writes the name as null`() {
        val encoded = CoverageVerificationPayload.encode(report = "jacoco.xml", minPercent = 75)
        assertTrue(
            encoded.value.contains("\"scopeKind\":\"report\"") &&
                encoded.value.contains("\"scopeName\":null") &&
                encoded.value.contains("\"required\":true"),
            "no-match must default to a failure and the report scope carries no name, got: ${encoded.value}",
        )
    }

    @Test
    fun `the facade verifies from inside a steps block, where a Jenkins author writes it`() {
        val spec = pipeline {
            stages {
                stage("coverage") {
                    steps {
                        sh("make-report")
                        verifyCoverage("target/site/jacoco/jacoco.xml", minPercent = 80)
                    }
                }
            }
        }

        val steps = spec.stages.single().steps
        assertEquals(2, steps.size, "the block declares its steps in order: $steps")
        val declared = assertInstanceOf(StepSpec.RegistryStepSpec::class.java, steps[1])
        assertEquals(verificationKey, declared.stepKey)
        assertTrue(
            declared.encodedInput.value.contains("\"report\":\"target/site/jacoco/jacoco.xml\"") &&
                declared.encodedInput.value.contains("\"minPercent\":80"),
            "the declaration inside steps must carry what the producer stated, got: ${declared.encodedInput.value}",
        )
    }

    @Test
    fun `the facade declares the same payload at stage level and inside a body`() {
        val stage = StageScope("parity")
        val body = stage.blockScope("steps")

        stage.verifyCoverage(report = "jacoco.xml", minPercent = 60, required = false)
        (body as StepBodyScope).verifyCoverage(report = "jacoco.xml", minPercent = 60, required = false)

        assertEquals(stage.steps(), body.steps())
    }

    @Test
    fun `the facade refuses the same input invariants the runtime decoder holds`() {
        val floor = assertThrows(IllegalArgumentException::class.java) {
            CoverageVerificationPayload.encode(report = "jacoco.xml", minPercent = 101)
        }
        assertTrue(floor.message!!.contains("minPercent"), floor.message)

        val nameless = assertThrows(IllegalArgumentException::class.java) {
            CoverageVerificationPayload.encode(report = "jacoco.xml", scopeKind = "package", minPercent = 50)
        }
        assertTrue(nameless.message!!.contains("package"), nameless.message)

        val namedReport = assertThrows(IllegalArgumentException::class.java) {
            CoverageVerificationPayload.encode(
                report = "jacoco.xml",
                scopeKind = "report",
                scopeName = "com/example",
                minPercent = 50,
            )
        }
        assertTrue(namedReport.message!!.contains("report scope"), namedReport.message)

        val unknownKind = assertThrows(IllegalArgumentException::class.java) {
            CoverageVerificationPayload.encode(report = "jacoco.xml", scopeKind = "module", minPercent = 50)
        }
        assertTrue(unknownKind.message!!.contains("module"), unknownKind.message)
    }
}
