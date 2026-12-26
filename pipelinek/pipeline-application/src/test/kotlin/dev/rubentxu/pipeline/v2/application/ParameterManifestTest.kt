package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.FormWidget
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.service.ServiceCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The manifest an operator approves for a script, read back as the declaration it was written
 * with.
 *
 * ## The guarantee under trial
 *
 * A manifest carries the SHA-256 of the script it describes, the declaration of the script's
 * parameters, the digest of that declaration and the version of the engine that wrote it, and
 * nothing else: the document is a closed shape, so a field this build does not know is a
 * manifest it cannot read, and not one whose extra field is ignored. The digest of a
 * declaration is injective, so two declarations that differ in anything are never named by the
 * same digest. The version of the engine is the link between the declaration and the engine
 * that produced it, and a manifest that names none is a manifest this build cannot read.
 *
 * ## Why each row is here
 *
 * - The trip proves the reader reads what the writer writes, in the declared order.
 * - The closed shape is tried with a field too many and a field too few, and with a text where
 *   a list belongs: each is a manifest this build cannot read.
 * - The digest is tried with the pairs a separator-joined text would confuse: a choice with a
 *   comma against two choices, an absent default against an empty one, and the same parameters
 *   in another order.
 * - The secret row proves the manifest carries the declaration and not the script: a literal
 *   of the script's body never reaches it.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ParameterManifestTest {

    @Test
    fun `a manifest is read back as the declaration it was written with`() {
        val manifest = ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION)

        val read = assertInstanceOf(ParameterManifestReading.Read::class.java, ParameterManifest.read(manifest))

        assertEquals(SCRIPT_SHA, read.manifest.scriptSha256)
        assertEquals(CONTRACT, read.manifest.contract, "the declaration comes back whole and in its order")
        assertEquals(ServiceCodec.parameterContractDigest(CONTRACT), read.manifest.contractSha256)
    }

    @Test
    fun `a manifest is read back with the version of the engine that wrote it`() {
        val manifest = ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION)

        val read = assertInstanceOf(ParameterManifestReading.Read::class.java, ParameterManifest.read(manifest))

        assertEquals(ENGINE_VERSION, read.manifest.engineVersion)
    }

    @Test
    fun `a manifest that names no engine is not read`() {
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION))

        assertUnreadable(
            JsonObject(document - "engineVersion").toString(),
            "a manifest that names no engine",
        )
    }

    @Test
    fun `a manifest with a field this build does not know is not read`() {
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION))
        val extended = JsonObject(document + ("source" to JsonPrimitive("println(1)")))

        assertUnreadable(extended.toString(), "a manifest with an extra field")
    }

    @Test
    fun `a manifest without one of its fields is not read`() {
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION))
        for (field in document.keys) {
            assertUnreadable(JsonObject(document - field).toString(), "a manifest without '$field'")
        }
    }

    @Test
    fun `a manifest of another shape is not read`() {
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION))

        assertUnreadable("not json", "a text that is not JSON")
        assertUnreadable("[]", "a list")
        assertUnreadable(
            JsonObject(document + ("schema" to JsonPrimitive("pipelinek.parameter-manifest/0"))).toString(),
            "a manifest of another schema",
        )
        assertUnreadable(
            JsonObject(document + ("contract" to JsonPrimitive("target"))).toString(),
            "a contract that is a text",
        )
        assertUnreadable(
            JsonObject(document + ("scriptSha256" to JsonPrimitive("not-a-digest"))).toString(),
            "a script digest that is not one",
        )
        val unquoted = document.toString().replace("\"string\"", "1")
        assertUnreadable(unquoted, "a type that is not a text")
        val blank = JsonObject(
            document + ("contract" to Json.parseToJsonElement("""[{"name":" ","type":"string"}]""")),
        )
        assertUnreadable(blank.toString(), "a parameter with a blank name")
        val extraKey = JsonObject(
            document + ("contract" to Json.parseToJsonElement("""[{"name":"a","type":"string","secret":"x"}]""")),
        )
        assertUnreadable(extraKey.toString(), "a parameter with a field this build does not know")
    }

    @Test
    fun `two declarations that differ in anything are not named by the same digest`() {
        val pairs = listOf(
            listOf(choice("mode", "a,b")) to listOf(choice("mode", "a", "b")),
            listOf(ParameterSpec("target", "string")) to
                listOf(ParameterSpec("target", "string", defaultValue = ParameterDefault.Text(""))),
            listOf(ParameterSpec("a", "string"), ParameterSpec("b", "string")) to
                listOf(ParameterSpec("b", "string"), ParameterSpec("a", "string")),
            listOf(ParameterSpec("ab", "string")) to listOf(ParameterSpec("a", "bstring")),
            listOf(ParameterSpec("target", "string", description = "one")) to
                listOf(ParameterSpec("target", "string", description = "another")),
            listOf(ParameterSpec("target", "string", required = false)) to
                listOf(ParameterSpec("target", "string", required = true)),
        )
        for ((left, right) in pairs) {
            assertNotEquals(
                ServiceCodec.parameterContractDigest(left),
                ServiceCodec.parameterContractDigest(right),
                "$left and $right are two declarations, and the digest names them as one",
            )
        }
    }

    @Test
    fun `a manifest with a boolean default is read with the flag it spells, and a JSON boolean is not a text`() {
        val legacy = manifestWith("""[{"name":"dryRun","type":"boolean","defaultValue":"false"}]""")
        val read = assertInstanceOf(ParameterManifestReading.Read::class.java, ParameterManifest.read(legacy))

        assertEquals(ParameterDefault.Flag(false), read.manifest.contract.single().defaultValue)
        assertEquals(false, read.manifest.contract.single().required, "a declared default was optional")

        for (entry in listOf(
            """{"name":"dryRun","type":"boolean","defaultValue":false}""",
            """{"name":"target","type":"string","defaultValue":true}""",
            """{"name":"target","type":"string","required":"true"}""",
        )) {
            assertUnreadable(manifestWith("[$entry]"), "the entry $entry")
        }
    }

    @Test
    fun `an obligation and a description travel in the manifest and come back as they were`() {
        val contract = listOf(
            ParameterSpec("target", "string", description = "where it deploys", required = true),
            ParameterSpec("region", "string", required = false),
        )
        val manifest = ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION)

        val read = assertInstanceOf(ParameterManifestReading.Read::class.java, ParameterManifest.read(manifest))

        assertEquals(contract, read.manifest.contract)
    }

    @Test
    fun `the manifest carries the declaration and not the script`(@TempDir root: Path) {
        val script = root.resolve("deploy.pipeline.kts")
        Files.writeString(script, "val token = \"$SECRET\"\npipeline { }\n")

        val manifest = ParameterManifest.encode(ParameterManifest.digestOf(script), CONTRACT, ENGINE_VERSION)

        assertFalse(manifest.contains(SECRET), "a literal of the script's body reached the manifest: $manifest")
        assertEquals(
            setOf("schema", "scriptSha256", "contract", "contractSha256", "engineVersion"),
            documentOf(manifest).keys,
            "the manifest carries its five fields and nothing else",
        )
    }

    @Test
    fun `the guided cases are read as the flat contract or refused naming the fault`() {
        val contract = listOf(ParameterSpec("SERVICE", "string"), ParameterSpec("REGION", "string"))
        val flat = assertInstanceOf(
            ParameterManifestReading.Read::class.java,
            ParameterManifest.read(ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION)),
        )
        val guided = assertInstanceOf(
            ParameterManifestReading.Read::class.java,
            ParameterManifest.read(guidedManifest(contract, "text", "pipelinek.form-ui/1", "REGION")),
        )
        assertEquals(contract, guided.manifest.contract, "the guided manifest carries the flat declaration")
        assertEquals(
            flat.manifest.contractSha256,
            guided.manifest.contractSha256,
            "the presentation never enters the digest that names the executable declaration",
        )
        assertEquals(2, (guided.manifest.form?.get("pages") as JsonArray).size, "the two pages are read")
        assertRefusedNaming(guidedManifest(contract, "text", "pipelinek.form-ui/1", "UNKNOWN"), "UNKNOWN")
        assertRefusedNaming(guidedManifest(contract, "text", "pipelinek.form-ui/9", "REGION"), "pipelinek.form-ui/9")
        assertRefusedNaming(guidedManifest(contract, "invalid", "pipelinek.form-ui/1", "REGION"), "SERVICE")
    }

    @Test
    fun `a guided manifest accepts only widgets compatible with the declared parameter type`() {
        val contract = listOf(
            ParameterSpec("SERVICE", "string"),
            ParameterSpec("NOTE", "string", defaultValue = ParameterDefault.Text("line1\nline2"), description = "first\nsecond", required = false),
            ParameterSpec("PUBLISH", "boolean", defaultValue = ParameterDefault.Flag(false), required = false),
            ParameterSpec("STAGE", "choice", ParameterDefault.Text("dev"), listOf("dev", "prod"), required = false),
            ParameterSpec("ENV", "dynamic", options = ParameterOptionSource("envs"), required = false),
        )
        val allowedWidgets = mapOf(
            "SERVICE" to setOf("text", "textarea"),
            "NOTE" to setOf("text", "textarea"),
            "PUBLISH" to setOf("toggle"),
            "STAGE" to setOf("select"),
            "ENV" to setOf("select"),
        )
        val flat = assertInstanceOf(
            ParameterManifestReading.Read::class.java,
            ParameterManifest.read(ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION)),
        )
        for (spec in contract) {
            for (widget in FormWidget.entries.map { it.name.lowercase() }) {
                val text = singleFieldGuidedManifest(contract, spec.name, widget)
                if (widget in allowedWidgets.getValue(spec.name)) {
                    val read = assertInstanceOf(
                        ParameterManifestReading.Read::class.java,
                        ParameterManifest.read(text),
                        "expected '${spec.type}' parameter '${spec.name}' to accept widget '$widget'",
                    )
                    assertEquals(flat.manifest.contractSha256, read.manifest.contractSha256)
                    assertEquals(contract, read.manifest.contract)
                } else {
                    val refused = assertInstanceOf(
                        ParameterManifestReading.Unreadable::class.java,
                        ParameterManifest.read(text),
                        "expected '${spec.type}' parameter '${spec.name}' to reject widget '$widget'",
                    )
                    assertTrue(spec.name in refused.detail, "refusal must name '${spec.name}': ${refused.detail}")
                    assertTrue(widget in refused.detail, "refusal must name '$widget': ${refused.detail}")
                    assertTrue(spec.type in refused.detail, "refusal must name '${spec.type}': ${refused.detail}")
                }
            }
        }
        val unknownTypeContract = listOf(ParameterSpec("MYSTERY", "mystery"))
        assertRefusedNaming(singleFieldGuidedManifest(unknownTypeContract, "MYSTERY", "text"), "MYSTERY")
    }

    @Test
    fun `an incompatible widget is rejected inside pages, groups and top-level fields`() {
        val contract = listOf(ParameterSpec("PUBLISH", "boolean", ParameterDefault.Flag(false), required = false))
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION))
        val forms = listOf(
            """{"schema":"pipelinek.form-ui/1","pages":[{"id":"p","groups":[],"fields":[{"name":"PUBLISH","widget":"textarea"}]}],"groups":[],"fields":[]}""",
            """{"schema":"pipelinek.form-ui/1","pages":[],"groups":[{"id":"g","fields":[{"name":"PUBLISH","widget":"textarea"}]}],"fields":[]}""",
            """{"schema":"pipelinek.form-ui/1","pages":[],"groups":[],"fields":[{"name":"PUBLISH","widget":"textarea"}]}""",
        )
        for (form in forms) {
            val text = JsonObject(document + ("form" to Json.parseToJsonElement(form))).toString()
            assertRefusedNaming(text, "PUBLISH")
        }
    }

    @Test
    fun `a guided textarea manifest preserves newlines, valid choices and execution digest`() {
        val contract = listOf(
            ParameterSpec("NOTE", "string", defaultValue = ParameterDefault.Text("alpha\nbeta"), description = "line one\nline two", required = false),
            ParameterSpec("STAGE", "choice", ParameterDefault.Text("dev"), listOf("dev", "prod"), required = false),
            ParameterSpec("ENV", "dynamic", options = ParameterOptionSource("envs"), required = false),
        )
        val form = """{"schema":"pipelinek.form-ui/1","pages":[],"groups":[],"fields":[""" +
            """{"name":"NOTE","widget":"textarea"},""" +
            """{"name":"STAGE","widget":"select"},""" +
            """{"name":"ENV","widget":"select"}]}"""
        val flat = assertInstanceOf(
            ParameterManifestReading.Read::class.java,
            ParameterManifest.read(ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION)),
        )
        val guided = assertInstanceOf(
            ParameterManifestReading.Read::class.java,
            ParameterManifest.read(
                ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION, Json.parseToJsonElement(form).jsonObject),
            ),
        )
        assertEquals(flat.manifest.contractSha256, guided.manifest.contractSha256)
        assertEquals(ParameterDefault.Text("alpha\nbeta"), guided.manifest.contract[0].defaultValue)
        assertEquals("line one\nline two", guided.manifest.contract[0].description)
        assertEquals(listOf("dev", "prod"), guided.manifest.contract[1].choices)
        assertEquals(ParameterOptionSource("envs"), guided.manifest.contract[2].options)
    }

    @Test
    fun `the digest of a script is the SHA-256 of its bytes`(@TempDir root: Path) {
        val script = root.resolve("empty.pipeline.kts")
        Files.write(script, ByteArray(0))

        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ParameterManifest.digestOf(script),
        )
    }

    private fun assertUnreadable(text: String, what: String) {
        assertInstanceOf(
            ParameterManifestReading.Unreadable::class.java,
            ParameterManifest.read(text),
            "$what was read as a manifest: $text",
        )
    }

    private fun assertRefusedNaming(text: String, fault: String) {
        val refused = assertInstanceOf(ParameterManifestReading.Unreadable::class.java, ParameterManifest.read(text))
        assertTrue(fault in refused.detail, "the refusal does not name '$fault': ${refused.detail}")
    }

    private fun singleFieldGuidedManifest(contract: List<ParameterSpec>, name: String, widget: String): String {
        val form = "{\"schema\":\"pipelinek.form-ui/1\",\"pages\":[" +
            "{\"id\":\"one\",\"groups\":[],\"fields\":[{\"name\":\"$name\",\"widget\":\"$widget\"}]}]," +
            "\"groups\":[],\"fields\":[]}"
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION))
        return JsonObject(document + ("form" to Json.parseToJsonElement(form))).toString()
    }

    /** The flat manifest of [contract] carrying a two-page presentation beside it. */
    private fun guidedManifest(contract: List<ParameterSpec>, widget: String, schema: String, second: String): String {
        val form = "{\"schema\":\"$schema\",\"pages\":[" +
            "{\"id\":\"one\",\"groups\":[],\"fields\":[{\"name\":\"SERVICE\",\"label\":\"Service\",\"widget\":\"$widget\"}]}," +
            "{\"id\":\"two\",\"groups\":[],\"fields\":[{\"name\":\"$second\",\"label\":\"Region\",\"widget\":\"text\"}]}]," +
            "\"groups\":[],\"fields\":[]}"
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, contract, ENGINE_VERSION))
        return JsonObject(document + ("form" to Json.parseToJsonElement(form))).toString()
    }

    private fun documentOf(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    /** The manifest of [contract] bound to [SCRIPT_SHA]. */
    private fun manifestWith(contract: String): String {
        val document = documentOf(ParameterManifest.encode(SCRIPT_SHA, CONTRACT, ENGINE_VERSION))
        return JsonObject(document + ("contract" to Json.parseToJsonElement(contract))).toString()
    }

    private companion object {
        const val SCRIPT_SHA: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val ENGINE_VERSION: String = "0.109.0"
        const val SECRET: String = "ghp_literal-of-the-body-0123456789"

        fun choice(name: String, vararg choices: String) =
            ParameterSpec(name, "choice", ParameterDefault.Text(choices.first()), choices.toList())

        val CONTRACT: List<ParameterSpec> = listOf(
            ParameterSpec("target", "string", description = "the environment to deploy to"),
            ParameterSpec("dryRun", "boolean", ParameterDefault.Flag(false), required = false),
            ParameterSpec("region", "choice", ParameterDefault.Text("eu"), listOf("eu", "us"), required = false),
            ParameterSpec("mode", "string", ParameterDefault.Text("fast"), required = true),
        )
    }
}
