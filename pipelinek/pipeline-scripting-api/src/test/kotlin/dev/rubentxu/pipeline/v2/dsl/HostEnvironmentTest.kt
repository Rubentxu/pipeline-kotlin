package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.MapRuntimeConfig
import dev.rubentxu.pipeline.v2.domain.RuntimeConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The host lookup: one variable or property name, either defined or missing.
 *
 * ## The guarantee under trial
 *
 * [HostEnvironment] is the one place that decides defined against missing
 * over the [RuntimeConfig] port: a defined empty text is a value and not an
 * absence, an absent property keeps the caller's default without writing
 * any global, and the stub — a script built without a port behind it —
 * answers through the same decision instead of carrying a second copy. The
 * scopes delegate their host layer here, so a pipeline and a stage read the
 * same answers the rows below read directly.
 *
 * ## Why the instrument is this cheap
 *
 * The decision is a pure translation of the port's answers, so the rows ask
 * a port double — including one that fails, for the error case — and the
 * map adapter the domain ships for tests, which is the real adapter this
 * module's tests can reach. The production system adapter lives in the
 * runtime module, which this module cannot depend on; it answers through
 * the same port contract and its own module owns its rows. The consumer row
 * builds a real pipeline through the plain entry point, so the delegation
 * is observed where a script observes it.
 */
class HostEnvironmentTest {

    @Test
    fun `a defined empty value is not missing`() {
        hosts().forEach { (label, host) ->
            assertEquals(HostVariable.Defined(""), host.variable("EMPTY"), label)
            assertEquals("", host.env("EMPTY"), label)
            assertEquals(HostVariable.Defined("value"), host.variable("PRESENT"), label)
            assertEquals(HostVariable.Missing, host.variable("ABSENT"), label)
            assertNull(host.env("ABSENT"), label)

            assertEquals(HostVariable.Defined(""), host.property("EMPTY_PROP"), label)
            assertEquals("", host.property("EMPTY_PROP", "fallback"), label)
            assertEquals(HostVariable.Missing, host.property("ABSENT_PROP"), label)
        }
    }

    @Test
    fun `an absent property keeps the caller default and writes no global`() {
        val absent = "pipelinek.host-environment.absent-property"
        assertNull(System.getProperty(absent), "the row premise: the property starts undefined")

        hosts().forEach { (label, host) ->
            assertEquals("fallback", host.property(absent, "fallback"), label)
            assertEquals("bound", host.property("BOUND_PROP", "fallback"), label)
        }

        assertNull(
            System.getProperty(absent),
            "reading an absent property must not install it as a defined one",
        )
    }

    @Test
    fun `the default is decided here and not taken from the port two-argument lookup`() {
        val nothingDefined = HostEnvironment(BrokenDefaultConfig(propertyValue = null))
        assertEquals("caller", nothingDefined.property("ANY", "caller"))

        val somethingDefined = HostEnvironment(BrokenDefaultConfig(propertyValue = "real"))
        assertEquals("real", somethingDefined.property("ANY", "caller"))
    }

    @Test
    fun `platform facts pass through the port`() {
        val host = HostEnvironment(
            LookupConfig(osNameValue = "Linux", userDirValue = "/workspace-x"),
        )

        assertEquals("Linux", host.osName())
        assertEquals("/workspace-x", host.userDir())
        assertEquals(
            "Windows 11",
            HostEnvironment(
                MapRuntimeConfig(emptyMap(), mapOf("os.name" to "Windows 11")),
            ).osName(),
        )
    }

    @Test
    fun `the stub answers nothing through the same decision`() {
        val host = HostEnvironment(StubRuntimeConfig)

        assertEquals(HostVariable.Missing, host.variable("TARGET"))
        assertNull(host.env("TARGET"))
        assertEquals(HostVariable.Missing, host.property("any.property"))
        assertEquals("fallback", host.property("any.property", "fallback"))
        assertEquals("", host.osName())
        assertEquals("", host.userDir())

        assertNull(StubRuntimeConfig.env("TARGET"))
        assertNull(StubRuntimeConfig.property("any.property"))
        assertEquals("fallback", StubRuntimeConfig.property("any.property", "fallback"))
        assertEquals("", StubRuntimeConfig.osName())
        assertEquals("", StubRuntimeConfig.userDir())
    }

    @Test
    fun `a port failure reaches the reader instead of a fabricated answer`() {
        val host = HostEnvironment(ThrowingConfig())

        assertThrows(IllegalStateException::class.java) { host.variable("TARGET") }
        assertThrows(IllegalStateException::class.java) { host.env("TARGET") }
        assertThrows(IllegalStateException::class.java) { host.property("any.property", "fallback") }
    }

    @Test
    fun `a pipeline and a stage read the host layer through the owner`() {
        val config = MapRuntimeConfig(
            env = mapOf("TARGET" to "bound", "EMPTY" to ""),
            properties = mapOf("os.name" to "Linux"),
        )

        var pipelineTarget: String? = "not-read"
        var pipelineMissing: String? = "not-read"
        var stageTarget: String? = "not-read"
        var stageEmpty: String? = "not-read"
        var stageUnix: Boolean? = null

        pipeline(config) {
            pipelineTarget = env("TARGET")
            pipelineMissing = env("ABSENT")
            stages {
                stage("build") {
                    stageTarget = env("TARGET")
                    stageEmpty = env("EMPTY")
                    stageUnix = isUnix()
                }
            }
        }

        assertEquals("bound", pipelineTarget)
        assertNull(pipelineMissing)
        assertEquals("bound", stageTarget)
        assertEquals("", stageEmpty)
        assertEquals(true, stageUnix)
    }

    /**
     * The two real shapes of host this module can reach: a port double that
     * answers from frozen maps, and the map adapter the domain ships.
     */
    private fun hosts(): List<Pair<String, HostEnvironment>> = listOf(
        "double" to HostEnvironment(
            LookupConfig(
                envValues = mapOf("EMPTY" to "", "PRESENT" to "value"),
                propertyValues = mapOf("EMPTY_PROP" to "", "BOUND_PROP" to "bound"),
            ),
        ),
        "map adapter" to HostEnvironment(
            MapRuntimeConfig(
                env = mapOf("EMPTY" to "", "PRESENT" to "value"),
                properties = mapOf("EMPTY_PROP" to "", "BOUND_PROP" to "bound"),
            ),
        ),
    )

    /** A port double that answers from frozen maps and knows no platform by default. */
    private class LookupConfig(
        private val envValues: Map<String, String> = emptyMap(),
        private val propertyValues: Map<String, String> = emptyMap(),
        private val osNameValue: String = "",
        private val userDirValue: String = "",
    ) : RuntimeConfig {
        override fun env(name: String): String? = envValues[name]

        override fun property(name: String): String? = propertyValues[name]

        override fun property(name: String, default: String): String = propertyValues[name] ?: default

        override fun osName(): String = osNameValue

        override fun userDir(): String = userDirValue
    }

    /**
     * A port double whose two-argument property lookup lies: it answers a
     * sentinel whatever the host holds, so a default taken from it would be
     * caught by the row that uses it.
     */
    private class BrokenDefaultConfig(private val propertyValue: String?) : RuntimeConfig {
        override fun env(name: String): String? = null

        override fun property(name: String): String? = propertyValue

        override fun property(name: String, default: String): String = "sentinel-from-port"

        override fun osName(): String = ""

        override fun userDir(): String = ""
    }

    /** A port double that fails every lookup, outside the port's missing contract. */
    private class ThrowingConfig : RuntimeConfig {
        override fun env(name: String): String? = throw IllegalStateException("port down")

        override fun property(name: String): String? = throw IllegalStateException("port down")

        override fun property(name: String, default: String): String =
            throw IllegalStateException("port down")

        override fun osName(): String = ""

        override fun userDir(): String = ""
    }
}
