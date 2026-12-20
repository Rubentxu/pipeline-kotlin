package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * The parameters a pipeline declares, and the description of them.
 *
 * ## The guarantee under trial
 *
 * That the declaration the author writes is the ONLY contract there is: the DSL offers one
 * function per type the product knows, the description is a projection of that declaration,
 * and the two cannot disagree.
 *
 * ## Why the description is tested HERE
 *
 * Because the description is a function of the declaration, and a function that is tested
 * apart from its argument can be tested against anything. The rows build the declaration
 * with the DSL and describe it, so a projection that read something else would fail here.
 *
 * ## Why the rows write the OLD spelling
 *
 * Because that spelling has to keep working, and these rows are where that is pinned: a
 * declaration written with `default = ` has to reach the description with the same value it
 * always did. The notice it carries is measured where the COMPILER is, in the module that
 * compiles scripts.
 */
@Suppress("DEPRECATION")
class PipelineParametersTest {

    @Test
    fun `the DSL declares the three types it knows`() {
        val spec = pipeline {
            parameters {
                string("target", default = "staging")
                boolean("dryRun")
                choice("mode", values = listOf("fast", "safe"), default = "safe")
            }
        }

        assertEquals(3, spec.parameters.size)
        assertEquals("target", spec.parameters[0].name)
        assertEquals(RunInputs.TYPE_STRING, spec.parameters[0].type)
        assertEquals(ParameterDefault.Text("staging"), spec.parameters[0].defaultValue)
        assertEquals("dryRun", spec.parameters[1].name)
        assertEquals(RunInputs.TYPE_BOOLEAN, spec.parameters[1].type)
        assertEquals(ParameterDefault.Absent, spec.parameters[1].defaultValue)
        assertEquals("mode", spec.parameters[2].name)
        assertEquals(RunInputs.TYPE_CHOICE, spec.parameters[2].type)
        assertEquals(listOf("fast", "safe"), spec.parameters[2].choices)
    }

    @Test
    fun `a boolean declaration carries the boolean default as a flag and never as a text`() {
        val spec = pipeline {
            parameters {
                boolean("dryRun", default = true)
                boolean("publish", defaultValue = false)
            }
        }

        assertEquals(ParameterDefault.Flag(true), spec.parameters[0].defaultValue)
        assertEquals(ParameterDefault.Flag(false), spec.parameters[1].defaultValue)
    }

    @Test
    fun `a declaration keeps the obligation apart from the default and carries its description`() {
        val spec = pipeline {
            parameters {
                string("target", defaultValue = "staging", description = "the environment to deploy to")
                string("token", required = false, description = "the token of the registry")
                string("empty", defaultValue = "")
                string("missing")
            }
        }

        val target = spec.parameters[0]
        assertEquals(ParameterDefault.Text("staging"), target.defaultValue)
        assertEquals(false, target.required, "a declared default keeps the parameter optional")
        assertEquals("the environment to deploy to", target.description)

        val token = spec.parameters[1]
        assertEquals(ParameterDefault.Absent, token.defaultValue)
        assertEquals(false, token.required, "an optional parameter may declare no default")
        assertEquals("the token of the registry", token.description)

        val empty = spec.parameters[2]
        assertEquals(ParameterDefault.Text(""), empty.defaultValue)
        assertEquals(false, empty.required, "declaring the empty text is declaring a default")
        assertEquals(null, empty.description, "no description is not the empty text")

        val missing = spec.parameters[3]
        assertEquals(ParameterDefault.Absent, missing.defaultValue)
        assertEquals(true, missing.required, "no default keeps the historical obligation")
    }

    @Test
    fun `the description reflects the obligation and the description of each parameter`() {
        val spec = pipeline {
            parameters {
                string("target", defaultValue = "staging", required = true, description = "where it deploys")
                string("token", required = false)
            }
        }

        val description = ParameterDescription.of(spec.parameters)
        val properties = description["properties"] as JsonObject

        assertEquals("where it deploys", (properties["target"] as JsonObject).string("description"))
        assertEquals("staging", (properties["target"] as JsonObject).string("default"))
        assertEquals(null, (properties["token"] as JsonObject)["description"], "no description is not emitted")
        val required = description["required"] as JsonArray
        assertEquals(listOf("target"), required.map { (it as JsonPrimitive).content })
    }

    @Test
    fun `a pipeline that declares no parameters declares none`() {
        val spec = pipeline { }

        assertTrue(spec.parameters.isEmpty())
    }

    @Test
    fun `the description says which parameters are required and which carry a default`() {
        val spec = pipeline {
            parameters {
                string("target", default = "staging")
                boolean("dryRun")
                choice("mode", values = listOf("fast", "safe"))
            }
        }

        val description = ParameterDescription.of(spec.parameters)

        assertEquals(ParameterDescription.DIALECT, description.string("\$schema"))
        assertEquals("object", description.string("type"))
        assertEquals(JsonPrimitive(false), description["additionalProperties"])
        val properties = description["properties"] as JsonObject
        assertEquals(3, properties.size)
        assertEquals("staging", (properties["target"] as JsonObject).string("default"))
        // The boolean is a TEXT with two accepted texts, because that is what travels.
        assertEquals("string", (properties["dryRun"] as JsonObject).string("type"))
        val choices = (properties["mode"] as JsonObject)["enum"] as JsonArray
        assertEquals(listOf("fast", "safe"), choices.map { (it as JsonPrimitive).content })
        val required = description["required"] as JsonArray
        assertEquals(listOf("dryRun", "mode"), required.map { (it as JsonPrimitive).content })
    }

    @Test
    fun `the description of a pipeline that declares nothing is an object with no properties`() {
        val description = ParameterDescription.of(emptyList())

        assertEquals(0, (description["properties"] as JsonObject).size)
        assertEquals(0, (description["required"] as JsonArray).size)
    }

    @Test
    fun `the description of a boolean is a text and not a JSON boolean`() {
        // The values of the parameters travel as TEXTS, and the description has to describe
        // what travels: a consumer that built a JSON boolean out of this schema would send
        // something the product refuses.
        val spec = pipeline {
            parameters {
                boolean("dryRun")
            }
        }

        val description = ParameterDescription.of(spec.parameters)
        val property = (description["properties"] as JsonObject)["dryRun"] as JsonObject

        assertEquals("string", property.string("type"))
        assertEquals(listOf("true", "false"), (property["enum"] as JsonArray).map { (it as JsonPrimitive).content })
    }

    @Test
    fun `the reserved-name pattern is a regular expression the declared dialect reads`() {
        // The document declares its patterns as ECMAScript expressions evaluated with the
        // Unicode flag. A rejection rule written in a quoting form of another regex flavour
        // reads as an error there, so the projection has to be evaluated by that parser.
        val spec = pipeline {
            parameters {
                string("target")
            }
        }
        val propertyNames = ParameterDescription.of(spec.parameters)["propertyNames"] as JsonObject
        val reservedPattern = ((propertyNames["not"] as JsonObject)["pattern"] as JsonPrimitive).content

        assertTrue(
            !reservedPattern.contains("\\Q"),
            "the pattern quotes itself with a form of another dialect: $reservedPattern",
        )
        assertTrue(
            !reservedPattern.contains("\\E"),
            "the pattern quotes itself with a form of another dialect: $reservedPattern",
        )

        assumeTrue(nodeAvailable(), "node is not available to evaluate the declared dialect")
        val reserved = RunInputs.RESERVED_PREFIXES.map { prefix -> prefix + "TARGET" }
        val lookalikes = listOf(
            "MY_" + RunInputs.RESERVED_PREFIXES.first() + "TARGET",
            RunInputs.RESERVED_PREFIXES.first().removeSuffix("_") + "TARGET",
        )
        val script = listOf(
            "const re = new RegExp(process.argv[1], \"u\");",
            "const reserved = JSON.parse(process.argv[2]);",
            "const lookalikes = JSON.parse(process.argv[3]);",
            "for (const name of reserved) {",
            "  if (!re.test(name)) { console.error(\"reserved name not matched: \" + name); process.exit(1); }",
            "}",
            "for (const name of lookalikes) {",
            "  if (re.test(name)) { console.error(\"non-reserved name matched: \" + name); process.exit(2); }",
            "}",
        ).joinToString("\n")

        val process = ProcessBuilder(
            "node",
            "-e",
            script,
            reservedPattern,
            JsonArray(reserved.map { JsonPrimitive(it) }).toString(),
            JsonArray(lookalikes.map { JsonPrimitive(it) }).toString(),
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { reader -> reader.readText() }
        assertEquals(0, process.waitFor(), "the declared dialect rejected the pattern '$reservedPattern': $output")
    }

    /** Whether the node interpreter is on the path and can start. */
    private fun nodeAvailable(): Boolean = try {
        val process = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        process.inputStream.bufferedReader().use { reader -> reader.readText() }
        process.waitFor() == 0
    } catch (_: IOException) {
        false
    }

    /** The text [key] holds, or null when it holds none. */
    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.content
}
