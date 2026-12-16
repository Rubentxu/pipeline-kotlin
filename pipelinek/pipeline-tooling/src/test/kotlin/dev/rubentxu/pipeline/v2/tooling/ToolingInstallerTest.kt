package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolRecipe
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * The versioned facade over the reading and installing openings.
 *
 * The guarantee under trial is the shape of the entry itself: typed
 * options state the mode, a reading opening resolves what stands
 * installed without the installer ever running, an installing opening
 * obtains a missing release, an offline opening refuses it by name, and
 * the identity a sealed package declares is read — or refused — before
 * any provider of that package is built.
 */
class ToolingInstallerTest {

    @TempDir
    lateinit var temp: Path

    private val toolsRoot: Path get() = temp.resolve("tools")
    private val counter: Path get() = temp.resolve("installs.log")

    private fun writeInstaller(): Path {
        val script = temp.resolve("fixture-installer.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "2099.1.0 fixture"; exit 0; fi
            echo install >> "$counter"
            spec="${'$'}2"
            target="${'$'}3"
            version=${'$'}(printf %s "${'$'}spec" | sed 's/.*@//')
            mkdir -p "${'$'}target/bin"
            printf '#!/bin/sh\necho probe-%s\n' "${'$'}version" > "${'$'}target/bin/probe"
            chmod +x "${'$'}target/bin/probe"
            """.trimIndent(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        return script
    }

    private fun catalogue() = ToolCatalogue(
        recipes = listOf(
            ToolRecipe(
                name = "probe",
                version = "1",
                platform = ToolPlatform("linux-x64"),
                backend = "fixture",
                toolSpec = "fixture:probe@1",
                source = "fixture://approved/probe/1",
                binDirs = listOf("bin"),
                exports = mapOf("PROBE_HOME" to "."),
                executables = listOf("bin/probe"),
            ),
        ),
        allowedBackends = listOf("fixture"),
        allowedSources = listOf("fixture://approved/"),
    )

    private fun generousLimits() = ToolInstallLimits(
        timeoutSeconds = 30,
        maxOutputBytes = 1_048_576,
        maxInstalledBytes = 1_048_576,
        maxInstalledFiles = 1_000,
    )

    private fun placeTree() {
        val bin = toolsRoot.resolve("probe").resolve("1").resolve("bin")
        Files.createDirectories(bin)
        val executable = bin.resolve("probe")
        Files.writeString(executable, "#!/bin/sh\necho probe\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.writeString(
            toolsRoot.resolve("probe").resolve("1").resolve("tool.json"),
            """{"name":"probe","version":"1","digest":"sha256:present","binDirs":["bin"],"exports":{}}""",
        )
    }

    private fun installCount(): Int =
        if (Files.exists(counter)) Files.readAllLines(counter).size else 0

    private fun requirement() = ToolRequirement("probe", "1")

    @Test
    fun `the descriptor declares the contract version and its maturity`() {
        assertEquals(1, ToolingInstaller.descriptor.contractVersion)
        assertEquals(ToolingMaturity.EXPERIMENTAL, ToolingInstaller.descriptor.maturity)
        assertEquals(ToolingInstaller.CONTRACT_VERSION, ToolingInstaller.descriptor.contractVersion)
    }

    @Test
    fun `read-only mode resolves the installed tree without the installer running`() {
        placeTree()
        val script = writeInstaller()

        val provider = ToolingInstaller.create(
            ToolingOptions(
                root = toolsRoot,
                mode = ToolingMode.READ_ONLY,
                installerCommand = listOf(script.toString()),
            ),
        )
        val acquired = assertInstanceOf<ToolAcquisition.Acquired>(provider.acquire(requirement()))

        assertEquals("probe", acquired.handle.materialization.release.name)
        assertEquals(0, installCount())
        acquired.handle.close()
    }

    @Test
    fun `read-only options carrying a catalogue are refused at construction`() {
        val error = assertThrows<IllegalArgumentException> {
            ToolingOptions(root = toolsRoot, mode = ToolingMode.READ_ONLY, catalogue = catalogue())
        }

        assertTrue(error.message.orEmpty().contains("no catalogue"), error.message)
    }

    @Test
    fun `install options without a catalogue or its named error are refused at construction`() {
        val error = assertThrows<IllegalArgumentException> {
            ToolingOptions(root = toolsRoot, mode = ToolingMode.INSTALL)
        }

        assertTrue(error.message.orEmpty().contains("needs a catalogue"), error.message)
    }

    @Test
    fun `install mode installs a missing release and resolves it`() {
        val script = writeInstaller()
        val provider = ToolingInstaller.create(
            ToolingOptions(
                root = toolsRoot,
                mode = ToolingMode.INSTALL,
                catalogue = catalogue(),
                limits = generousLimits(),
                lockFile = temp.resolve("tool-lock.json"),
                installerCommand = listOf(script.toString()),
                platform = ToolPlatform("linux-x64"),
                cancelled = { false },
            ),
        )

        val acquired = assertInstanceOf<ToolAcquisition.Acquired>(provider.acquire(requirement()))

        assertTrue(Files.isRegularFile(toolsRoot.resolve("probe").resolve("1").resolve("manifest.json")))
        assertEquals(1, installCount())
        acquired.handle.close()
    }

    @Test
    fun `offline mode refuses a missing release without the installer running`() {
        val script = writeInstaller()
        val provider = ToolingInstaller.create(
            ToolingOptions(
                root = toolsRoot,
                mode = ToolingMode.OFFLINE,
                catalogue = catalogue(),
                limits = generousLimits(),
                lockFile = temp.resolve("tool-lock.json"),
                installerCommand = listOf(script.toString()),
                platform = ToolPlatform("linux-x64"),
                cancelled = { false },
            ),
        )

        val refused = assertInstanceOf<ToolAcquisition.Refused>(provider.acquire(requirement()))

        assertInstanceOf<ToolRefusal.OfflineUnavailable>(refused.reason)
        assertEquals(0, installCount())
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
    }

    @Test
    fun `the sealed check reads this package identity as compatible`() {
        val check = ToolingInstaller.sealedCheck(ToolingInstaller::class.java.classLoader)

        val compatible = assertInstanceOf<ToolingSealedCheck.Compatible>(check)
        assertEquals(ToolingInstaller.descriptor, compatible.descriptor)
    }

    @Test
    fun `the sealed check refuses an incompatible package identity`() {
        val stubRoot = temp.resolve("stub-classes")
        Files.createDirectories(stubRoot)
        val source = temp.resolve("stub-src").resolve("dev").resolve("rubentxu").resolve("pipeline").resolve("v2")
            .resolve("tooling")
        Files.createDirectories(source)
        val stub = source.resolve("ToolingInstaller.java")
        Files.writeString(
            stub,
            """
            package dev.rubentxu.pipeline.v2.tooling;
            public final class ToolingInstaller {
                public static final int CONTRACT_VERSION = 999;
                private ToolingInstaller() { }
            }
            """.trimIndent(),
        )
        val javac = Path.of(System.getProperty("java.home"), "bin", "javac")
        assertTrue(Files.isExecutable(javac), "a JDK is required to build the stub")
        val process = ProcessBuilder(javac.toString(), "-d", stubRoot.toString(), stub.toString())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, process.waitFor(), output)
        val stubLoader = URLClassLoader(arrayOf(stubRoot.toUri().toURL()), null)
        stubLoader.use {
            val check = ToolingInstaller.sealedCheck(it)

            val incompatible = assertInstanceOf<ToolingSealedCheck.Incompatible>(check)
            assertEquals(ToolingInstaller.CONTRACT_VERSION, incompatible.expectedVersion)
            assertEquals(999, incompatible.foundVersion)
            assertTrue(incompatible.message.contains("999"), incompatible.message)
        }
    }

    @Test
    fun `the sealed check answers unreadable when no facade stands on the loader`() {
        val empty = temp.resolve("empty")
        Files.createDirectories(empty)
        val loader = URLClassLoader(arrayOf(empty.toUri().toURL()), null)
        loader.use {
            val check = ToolingInstaller.sealedCheck(it)

            assertInstanceOf<ToolingSealedCheck.Unreadable>(check)
        }
    }
}
