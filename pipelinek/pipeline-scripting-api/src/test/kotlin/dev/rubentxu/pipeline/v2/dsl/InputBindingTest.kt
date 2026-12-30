package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The binding of a declaration to the values a run delivered, read back as cases.
 *
 * ## The guarantee under trial
 *
 * Absence, the empty text, `false` and an explicit value are four different
 * answers, in the typed read and in the environment view alike: a parameter
 * nobody delivered with no declared default is absent, a parameter delivered
 * as `""` is the empty text, a parameter delivered as `"false"` is the flag
 * `false`, and a parameter nobody delivered answers the default its declaration
 * carries. The declaration a read sees is the one collected so far.
 *
 * ## Why the instrument is this cheap
 *
 * A binding is plain data plus the one rule that resolves it, so the rows bind
 * real declarations — the ones a `pipeline { }` block writes — to a map of
 * delivered values and read the cases back. No infrastructure stands between
 * the two, so a row that goes red names the binding rule that broke.
 */
class InputBindingTest {

    /** The declaration [block] writes, as the list a binding reads it through. */
    private fun declared(block: ParametersScope.() -> Unit): List<ParameterSpec> =
        pipeline { parameters(block) }.parameters

    @Test
    fun `absence and the delivered empty text stay apart`() {
        val binding = InputBinding {
            declared {
                string("absent", required = false)
                string("empty", required = false)
            }
        }
        binding.bind(PipelineInputs.of(mapOf("empty" to "")))

        assertEquals(ParameterValue.Absent, binding.value("absent"))
        assertNull(binding.environmentValue("absent"))
        assertEquals(ParameterValue.Text(""), binding.value("empty"))
        assertEquals("", binding.environmentValue("empty"))
    }

    @Test
    fun `a delivered value wins over the declared default and the default answers otherwise`() {
        val specs = declared { string("target", defaultValue = "staging") }
        val deliveredBinding = InputBinding { specs }
        deliveredBinding.bind(PipelineInputs.of(mapOf("target" to "prod")))

        assertEquals(ParameterValue.Text("prod"), deliveredBinding.value("target"))
        assertEquals("prod", deliveredBinding.environmentValue("target"))

        val defaultBinding = InputBinding { specs }
        defaultBinding.bind(PipelineInputs.EMPTY)

        assertEquals(ParameterValue.Text("staging"), defaultBinding.value("target"))
        assertEquals("staging", defaultBinding.environmentValue("target"))
    }

    @Test
    fun `an explicit false is a value and a declared false is not absence`() {
        val specs = declared {
            boolean("deploy", defaultValue = true)
            boolean("dryRun", defaultValue = false)
            boolean("untouched")
        }
        val binding = InputBinding { specs }
        binding.bind(PipelineInputs.of(mapOf("deploy" to "false")))

        assertEquals(ParameterValue.Flag(false), binding.value("deploy"))
        assertEquals("false", binding.environmentValue("deploy"))
        assertEquals(ParameterValue.Flag(false), binding.value("dryRun"))
        assertEquals(ParameterValue.Absent, binding.value("untouched"))
        assertNull(binding.environmentValue("untouched"))
    }

    @Test
    fun `a delivered choice wins over the declared default`() {
        val binding = InputBinding {
            declared { choice("mode", values = listOf("fast", "safe"), defaultValue = "fast") }
        }
        binding.bind(PipelineInputs.of(mapOf("mode" to "safe")))

        assertEquals(ParameterValue.Choice("safe"), binding.value("mode"))
        assertEquals("safe", binding.environmentValue("mode"))
    }

    @Test
    fun `a binding nobody bound reads the declared defaults and absence`() {
        val binding = InputBinding {
            declared {
                string("target", defaultValue = "staging")
                string("absent", required = false)
            }
        }

        assertEquals(ParameterValue.Text("staging"), binding.value("target"))
        assertEquals(ParameterValue.Absent, binding.value("absent"))
    }

    @Test
    fun `binding again replaces the values the reads answer from`() {
        val binding = InputBinding { declared { string("target", defaultValue = "staging") } }
        binding.bind(PipelineInputs.of(mapOf("target" to "prod")))

        assertEquals(ParameterValue.Text("prod"), binding.value("target"))

        binding.bind(PipelineInputs.EMPTY)

        assertEquals(ParameterValue.Text("staging"), binding.value("target"))
    }

    @Test
    fun `the declaration a read sees is the one collected so far`() {
        val collected = mutableListOf<ParameterSpec>()
        val binding = InputBinding { collected }
        binding.bind(PipelineInputs.of(mapOf("target" to "prod")))

        val refusal = assertThrows(IllegalArgumentException::class.java) {
            binding.value("target")
        }
        assertTrue(
            refusal.message.orEmpty().contains("target"),
            "the read refused a name nobody had declared yet: ${refusal.message}",
        )

        collected.addAll(declared { string("target", defaultValue = "staging") })

        assertEquals(ParameterValue.Text("prod"), binding.value("target"))
    }

    @Test
    fun `an undeclared name is refused by the typed read and falls through the environment view`() {
        val binding = InputBinding { declared { string("target", defaultValue = "staging") } }
        binding.bind(PipelineInputs.EMPTY)

        val refusal = assertThrows(IllegalArgumentException::class.java) {
            binding.value("missing")
        }
        assertTrue(
            refusal.message.orEmpty().contains("missing"),
            "the refusal names the parameter: ${refusal.message}",
        )
        assertNull(binding.environmentValue("missing"))
    }

    @Test
    fun `the reader handed out answers the same cases as the binding`() {
        val binding = InputBinding { declared { string("target", defaultValue = "staging") } }
        binding.bind(PipelineInputs.of(mapOf("target" to "prod")))

        assertEquals(binding.value("target"), binding.reader().value("target"))
        assertEquals(
            binding.environmentValue("target"),
            binding.reader().environmentValue("target"),
        )
    }
}
