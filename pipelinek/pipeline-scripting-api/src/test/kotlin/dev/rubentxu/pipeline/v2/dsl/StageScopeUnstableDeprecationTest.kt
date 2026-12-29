package dev.rubentxu.pipeline.v2.dsl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The guarantee under trial: the deprecation of `unstable` offers no
 * migration suggestion that does not compile, and the legacy call keeps
 * declaring the same step it always declared.
 *
 * The rewrite the message names lives in the compiler (two steps), so no
 * single-expression replacement preserves the state and continuation the
 * call carries; a suggestion that named one would be a false replacement.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@Suppress("DEPRECATION")
class StageScopeUnstableDeprecationTest {

    @Test
    fun `the deprecation of unstable suggests no replacement`() {
        val deprecated = StageScope::unstable.annotations
            .filterIsInstance<Deprecated>()
            .singleOrNull()

        assertNotNull(deprecated, "unstable carries its deprecation notice")
        assertTrue(
            deprecated!!.replaceWith.expression.isBlank(),
            "no replacement is suggested: the notice documents the rewrite instead",
        )
        assertTrue(
            deprecated.message.contains("StageMarkedUnstable"),
            "the notice still names the rewrite the compiler performs",
        )
        assertFalse(
            deprecated.message.contains("emitEvent"),
            "the notice suggests no DSL verb the public surface does not offer",
        )
    }

    @Test
    fun `the legacy unstable call still declares the same step`() {
        val spec = pipeline {
            stages {
                stage("build") {
                    unstable("soft failure")
                }
            }
        }

        assertEquals(
            listOf(StepSpec.Unstable(message = "soft failure")),
            spec.stages.single().steps,
            "the deprecated call declares the step it always declared",
        )
    }
}
