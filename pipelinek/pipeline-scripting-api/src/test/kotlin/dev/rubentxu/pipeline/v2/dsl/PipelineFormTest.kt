package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.FormWidget
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The presentation a pipeline declares, and the section of the description that carries it.
 *
 * ## The guarantee under trial
 *
 * That the form is PRESENTATION and nothing else: it says where a parameter sits, what it is
 * called and how it is edited, and it never says which values are accepted. A form that
 * cannot be honoured is refused where it is declared, so a consumer is never handed a field
 * it cannot draw.
 *
 * ## Why the refusals are tested HERE
 *
 * Because a refusal is only a guarantee where it is raised: a form that names a parameter
 * nobody declares, or that asks for a widget the type cannot honour, is refused while the
 * pipeline is built. A row that inverted the predicate would prove the refusal is awake.
 *
 * ## Why the legacy document is tested HERE
 *
 * Because the section is OPTIONAL: a pipeline that declares no form is described by the
 * document every consumer already reads, and a reader that only knows that document is not
 * broken by the section.
 */
class PipelineFormTest {

    @Test
    fun `a pipeline that declares no form is described by its parameters alone`() {
        val spec = pipeline {
            parameters {
                string("target")
            }
        }

        assertNull(spec.form, "a pipeline that declares no form carries no descriptor")
        val description = ParameterDescription.of(spec.parameters, spec.form)
        assertNull(
            description[FormDescription.DECLARED_FORM],
            "the document of a pipeline without a form carries no presentation",
        )
    }

    @Test
    fun `an empty form presents no field and is not an error`() {
        val spec = pipeline {
            parameters {
                string("target")
            }
            form { }
        }

        val form = spec.form
        assertEquals(0, form!!.pages.size)
        assertEquals(0, form.groups.size)
        assertEquals(0, form.fields.size)
        val ui = ParameterDescription.of(spec.parameters, spec.form)[FormDescription.DECLARED_FORM] as JsonObject
        assertEquals(FormDescription.UI_SCHEMA, ui.string("schema"))
        assertEquals(0, (ui["pages"] as JsonArray).size)
        assertEquals(0, (ui["groups"] as JsonArray).size)
        assertEquals(0, (ui["fields"] as JsonArray).size)
        val properties = ParameterDescription.of(spec.parameters, spec.form)["properties"] as JsonObject
        assertEquals(1, properties.size, "the value of the parameter is still described")
    }

    @Test
    fun `a form may present a subset of the declared parameters`() {
        val spec = pipeline {
            parameters {
                string("target")
                boolean("dryRun")
            }
            form {
                field("target")
            }
        }

        val ui = ParameterDescription.of(spec.parameters, spec.form)[FormDescription.DECLARED_FORM] as JsonObject
        val fields = ui["fields"] as JsonArray
        assertEquals(1, fields.size, "the form presents the field it declares and no other")
        assertEquals("target", (fields[0] as JsonObject).string("name"))
        val properties = ParameterDescription.of(spec.parameters, spec.form)["properties"] as JsonObject
        assertEquals(
            2,
            properties.size,
            "the parameter the form does not present keeps being governed by the values",
        )
    }

    @Test
    fun `the description of a declaration without a form is the document every consumer reads`() {
        val spec = pipeline {
            parameters {
                string("target", defaultValue = "staging")
                boolean("dryRun")
            }
        }

        assertEquals(
            ParameterDescription.of(spec.parameters),
            ParameterDescription.of(spec.parameters, null),
            "the legacy descriptor and the one without a presentation are the same document",
        )
        assertFalse(
            ParameterDescription.of(spec.parameters).containsKey(FormDescription.DECLARED_FORM),
            "the legacy descriptor carries no presentation",
        )
    }

    @Test
    fun `the form carries the pages, the groups, the labels and the widgets`() {
        val spec = pipeline {
            parameters {
                string("target")
                boolean("dryRun")
                choice("mode", values = listOf("fast", "safe"))
            }
            form {
                page("general", "General") {
                    group("build", "Build") {
                        field("target", label = "Target repository", widget = FormWidget.TEXTAREA)
                    }
                    field("dryRun", label = "Dry run")
                }
                group("advanced", "Advanced") {
                    field("mode")
                }
            }
        }

        val form = spec.form
        assertEquals(1, form!!.pages.size)
        assertEquals("general", form.pages[0].id)
        assertEquals("General", form.pages[0].title)
        assertEquals(1, form.pages[0].groups.size)
        assertEquals("build", form.pages[0].groups[0].id)
        assertEquals("Target repository", form.pages[0].groups[0].fields[0].label)
        assertEquals(FormWidget.TEXTAREA, form.pages[0].groups[0].fields[0].widget)
        assertEquals(1, form.pages[0].fields.size)
        assertEquals("dryRun", form.pages[0].fields[0].name)
        assertEquals(1, form.groups.size)
        assertEquals("advanced", form.groups[0].id)

        val ui = ParameterDescription.of(spec.parameters, spec.form)[FormDescription.DECLARED_FORM] as JsonObject
        assertEquals(FormDescription.UI_SCHEMA, ui.string("schema"))
        val pages = ui["pages"] as JsonArray
        assertEquals(1, pages.size)
        val page = pages[0] as JsonObject
        assertEquals("general", page.string("id"))
        val groups = page["groups"] as JsonArray
        val target = (groups[0] as JsonObject)["fields"] as JsonArray
        val field = target[0] as JsonObject
        assertEquals("target", field.string("name"))
        assertEquals("Target repository", field.string("label"))
        assertEquals("textarea", field.string("widget"))
    }

    @Test
    fun `the widget of a field that declares none is the one its type implies`() {
        val spec = pipeline {
            parameters {
                string("target")
                boolean("dryRun")
                choice("mode", values = listOf("fast", "safe"))
            }
            form {
                field("target")
                field("dryRun")
                field("mode")
            }
        }

        val ui = ParameterDescription.of(spec.parameters, spec.form)[FormDescription.DECLARED_FORM] as JsonObject
        val fields = ui["fields"] as JsonArray
        assertEquals("text", (fields[0] as JsonObject).string("widget"))
        assertEquals("toggle", (fields[1] as JsonObject).string("widget"))
        assertEquals("select", (fields[2] as JsonObject).string("widget"))
    }

    @Test
    fun `the visibility of a field is the activity condition of its parameter`() {
        val spec = pipeline {
            parameters {
                string("mode", defaultValue = "fast")
                string("token", required = false)
                activeIf("token") { field("mode") isEqualTo text("secure") }
            }
            form {
                field("mode")
                field("token")
            }
        }

        val ui = ParameterDescription.of(spec.parameters, spec.form)[FormDescription.DECLARED_FORM] as JsonObject
        val fields = ui["fields"] as JsonArray
        val mode = fields[0] as JsonObject
        assertNull(mode["visibleWhen"], "a parameter nobody conditions carries no visibility")
        val token = fields[1] as JsonObject
        val visible = token["visibleWhen"] as JsonObject
        assertTrue(visible.toString().contains("mode"), "the visibility names the parameter it reads")
    }

    @Test
    fun `a field that names a parameter nobody declares is refused`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("target")
                }
                form {
                    field("region")
                }
            }
        }

        assertTrue(
            refusal.message!!.contains("the-form-names-a-parameter-nobody-declares"),
            "the refusal names another reason: ${refusal.message}",
        )
    }

    @Test
    fun `a field that asks for a widget the type cannot honour is refused`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("target")
                }
                form {
                    field("target", widget = FormWidget.TOGGLE)
                }
            }
        }

        assertTrue(
            refusal.message!!.contains("the-form-asks-for-a-widget-the-type-cannot-honour"),
            "the refusal names another reason: ${refusal.message}",
        )
    }

    @Test
    fun `two pages that carry the same id are refused`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("target")
                    string("region")
                }
                form {
                    page("general") { field("target") }
                    page("general") { field("region") }
                }
            }
        }

        assertTrue(
            refusal.message!!.contains("the-form-repeats-a-page-id"),
            "the refusal names another reason: ${refusal.message}",
        )
    }

    @Test
    fun `two fields that claim the same parameter are refused`() {
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            pipeline {
                parameters {
                    string("target")
                }
                form {
                    group("build") { field("target") }
                    field("target")
                }
            }
        }

        assertTrue(
            refusal.message!!.contains("the-form-claims-a-parameter-twice"),
            "the refusal names another reason: ${refusal.message}",
        )
    }

    @Test
    fun `the published widget compatibility rule matches the DSL form rule for every pair`() {
        val types = listOf(
            RunInputs.TYPE_STRING,
            RunInputs.TYPE_BOOLEAN,
            RunInputs.TYPE_CHOICE,
            RunInputs.TYPE_DYNAMIC,
        )
        for (type in types) {
            for (widget in FormWidget.entries) {
                val allowed = FormDescription.honoursWidget(type, widget)
                val build = {
                    pipeline {
                        parameters {
                            when (type) {
                                RunInputs.TYPE_STRING -> string("p")
                                RunInputs.TYPE_BOOLEAN -> boolean("p")
                                RunInputs.TYPE_CHOICE -> choice("p", values = listOf("a", "b"))
                                RunInputs.TYPE_DYNAMIC -> dynamic("p", providerId = "envs")
                                else -> error("unexpected type $type")
                            }
                        }
                        form {
                            field("p", widget = widget)
                        }
                    }
                }
                if (allowed) {
                    assertEquals(widget, build().form!!.fields.single().widget, "$type with $widget")
                } else {
                    val refusal = assertThrows(
                        IllegalArgumentException::class.java,
                        { build() },
                        "expected '$type' with '$widget' to be refused",
                    )
                    assertTrue(
                        refusal.message!!.contains("the-form-asks-for-a-widget-the-type-cannot-honour"),
                        "unexpected refusal for $type with $widget: ${refusal.message}",
                    )
                }
            }
        }
        assertFalse(FormDescription.honoursWidget("unknown", FormWidget.TEXT))
    }

    @Test
    fun `the section of the description is a section a standard reader ignores`() {
        val spec = pipeline {
            parameters {
                string("target")
            }
            form {
                field("target", label = "Target")
            }
        }

        val description = ParameterDescription.of(spec.parameters, spec.form)
        assertEquals(ParameterDescription.DIALECT, description.string("\$schema"))
        assertEquals("object", description.string("type"))
        assertTrue(
            description.containsKey(FormDescription.DECLARED_FORM),
            "the presentation travels as a section of the descriptor",
        )
    }

    private fun JsonObject.string(field: String): String? =
        (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
