package dev.rubentxu.pipeline.v2.tooling

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.tool.ToolAcquisition
import dev.rubentxu.pipeline.v2.domain.tool.ToolCatalogue
import dev.rubentxu.pipeline.v2.domain.tool.ToolInstallLimits
import dev.rubentxu.pipeline.v2.domain.tool.ToolPlatform
import dev.rubentxu.pipeline.v2.domain.tool.ToolRefusal
import dev.rubentxu.pipeline.v2.domain.tool.ToolRecipe
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.io.TempDir

/**
 * The catalogue-driven provider over a fixture installer.
 *
 * The fixture is a local executable that honours the same invocation the
 * real installer receives — a version probe, then an install of one exact
 * specification into one target path — and records every install, so each
 * row can say whether the installer ran. The guarantee under trial is the
 * whole path: a missing release is obtained only from an approved source
 * through an allowed backend, verified against its content, published with
 * its receipts, and reused on the next acquisition without the installer
 * running again; every deviation is refused by name before publication.
 */
class MiseToolProviderTest {

    @TempDir
    lateinit var temp: Path

    private val toolsRoot: Path get() = temp.resolve("tools")
    private val lockFile: Path get() = temp.resolve("tool-lock.json")
    private val counter: Path get() = temp.resolve("installs.log")
    private val arguments: Path get() = temp.resolve("installer-args.log")
    private val installerEnvironment: Path get() = temp.resolve("installer-env.log")

    private enum class InstallerMode { INSTALLS, FAILING, SLEEPING, NOISY, ESCAPING, ABSOLUTE_SHIM }

    private fun writeInstaller(
        mode: InstallerMode = InstallerMode.INSTALLS,
        concurrentLockJson: String? = null,
    ): Path {
        val lockWrite = concurrentLockJson?.let { json -> "printf '%s' '$json' > \"$lockFile\"\n" }.orEmpty()
        val body = when (mode) {
            InstallerMode.INSTALLS -> lockWrite + produceProbe()
            InstallerMode.FAILING -> "echo boom >&2\nexit 3\n"
            InstallerMode.SLEEPING -> "sleep 10\n"
            InstallerMode.NOISY -> "yes x | head -c 5000\n" + produceProbe()
            InstallerMode.ESCAPING -> produceProbe() + "ln -s /etc/hostname \"\$target/escape\"\n"
            // What `mise install-into` leaves behind: a dispatch shim naming the payload by
            // its absolute staging path, which stops resolving inside the tree once the
            // payload is moved into place under the installation root.
            InstallerMode.ABSOLUTE_SHIM -> produceProbe() +
                "mkdir -p \"\$target/.mise-bins\"\n" +
                "ln -s \"\$target/bin/probe\" \"\$target/.mise-bins/probe\"\n"
        }
        val script = temp.resolve("fixture-installer.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "2099.1.0 fixture"; exit 0; fi
            echo "${'$'}@" >> "$arguments"
            printf 'MISE_PARANOID=%s\n' "${'$'}{MISE_PARANOID-}" > "$installerEnvironment"
            spec="${'$'}2"
            target="${'$'}3"
            echo install >> "$counter"
            version=${'$'}(printf %s "${'$'}spec" | sed 's/.*@//')
            $body
            """.trimIndent(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        return script
    }

    private fun produceProbe(): String =
        "mkdir -p \"\$target/bin\"\n" +
            "printf '#!/bin/sh\\\\necho probe-%s\\\\n' \"\$version\" > \"\$target/bin/probe\"\n" +
            "chmod +x \"\$target/bin/probe\"\n"

    private fun catalogue(
        source: String = "fixture://approved/probe/1",
        backend: String = "fixture",
        allowedBackends: List<String> = listOf("fixture"),
        allowedSources: List<String> = listOf("fixture://approved/"),
        platform: ToolPlatform = ToolPlatform("linux-x64"),
    ) = ToolCatalogue(
        recipes = listOf(
            ToolRecipe(
                name = "probe",
                version = "1",
                platform = platform,
                backend = backend,
                toolSpec = "$backend:probe@1",
                source = source,
                binDirs = listOf("bin"),
                exports = mapOf("PROBE_HOME" to "."),
                executables = listOf("bin/probe"),
            ),
        ),
        allowedBackends = allowedBackends,
        allowedSources = allowedSources,
    )

    private fun provider(
        script: Path,
        catalogue: ToolCatalogue = catalogue(),
        limits: ToolInstallLimits = generousLimits(),
        offline: Boolean = false,
        platform: ToolPlatform = ToolPlatform("linux-x64"),
        pinned: String? = null,
        seededLock: Path? = null,
        cancelled: () -> Boolean = { false },
    ) = MiseToolProvider(
        root = toolsRoot,
        catalogue = catalogue,
        limits = limits,
        lockFile = lockFile,
        installerCommand = listOf(script.toString()),
        pinnedInstallerVersion = pinned,
        offline = offline,
        platform = platform,
        seededMiseLock = seededLock,
        cancelled = cancelled,
    )

    private fun generousLimits() = ToolInstallLimits(
        timeoutSeconds = 30,
        maxOutputBytes = 1_048_576,
        maxInstalledBytes = 1_048_576,
        maxInstalledFiles = 1_000,
    )

    private fun requirement(digest: String? = null) =
        ToolRequirement("probe", "1", digest?.let(::Digest))

    private fun catalogueFor(name: String) = ToolCatalogue(
        recipes = listOf(
            ToolRecipe(
                name = name,
                version = "1",
                platform = ToolPlatform("linux-x64"),
                backend = "fixture",
                toolSpec = "fixture:$name@1",
                source = "fixture://approved/$name/1",
                binDirs = listOf("bin"),
                executables = listOf("bin/$name"),
            ),
        ),
        allowedBackends = listOf("fixture"),
        allowedSources = listOf("fixture://approved/"),
    )

    private fun placeTree(name: String, digest: String) {
        val bin = toolsRoot.resolve(name).resolve("1").resolve("bin")
        Files.createDirectories(bin)
        val executable = bin.resolve(name)
        Files.writeString(executable, "#!/bin/sh\necho $name\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.writeString(
            toolsRoot.resolve(name).resolve("1").resolve("tool.json"),
            """{"name":"$name","version":"1","digest":"$digest","binDirs":["bin"],"exports":{}}""",
        )
    }

    private fun lockEntryJson(name: String, platform: String, digest: String): String =
        """{"name":"$name","version":"1","platform":"$platform","backend":"fixture",""" +
            """"toolSpec":"fixture:$name@1","source":"fixture://approved/$name/1","digest":"$digest"}"""

    private fun lockJson(vararg entries: String): String =
        entries.joinToString(prefix = """{"schema":1,"entries":[""", postfix = """]}""", separator = ",")

    private fun loadedLockNames(): List<String> =
        assertInstanceOf<LockLoad.Loaded>(ToolCatalogueFile.loadLock(lockFile))
            .lock.entries.map { it.name }

    private fun acquireOnBarrier(providers: List<MiseToolProvider>, requirements: List<ToolRequirement>): List<ToolAcquisition> {
        val barrier = CyclicBarrier(providers.size)
        val pool = Executors.newFixedThreadPool(providers.size)
        try {
            val futures = providers.zip(requirements).map { (providerToUse, requirement) ->
                pool.submit<ToolAcquisition> {
                    barrier.await(10, TimeUnit.SECONDS)
                    providerToUse.acquire(requirement)
                }
            }
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun installCount(): Int =
        if (Files.exists(counter)) Files.readAllLines(counter).size else 0

    private fun acquired(provider: MiseToolProvider): ToolAcquisition.Acquired =
        assertInstanceOf<ToolAcquisition.Acquired>(provider.acquire(requirement()))

    private fun refused(provider: MiseToolProvider): ToolRefusal =
        assertInstanceOf<ToolAcquisition.Refused>(provider.acquire(requirement())).reason

    @Test
    fun `a missing tool is installed from the approved source and activated verified`() {
        val script = writeInstaller()

        val acquired = acquired(provider(script))

        val materialization = acquired.handle.materialization
        assertEquals("probe", materialization.release.name)
        assertTrue(materialization.release.digest.value.startsWith("sha256:"))
        val installation = toolsRoot.resolve("probe").resolve("1")
        assertEquals(installation.toAbsolutePath().normalize().toString(), materialization.root)
        assertEquals(installation.toString(), materialization.exports["PROBE_HOME"])
        assertTrue(Files.isRegularFile(installation.resolve("tool.json")))
        assertTrue(Files.isRegularFile(installation.resolve("manifest.json")))
        assertTrue(Files.readString(lockFile).contains(materialization.release.digest.value))
        assertTrue(Files.readString(installation.resolve("bin").resolve("probe")).contains("probe-1"))
        assertEquals(1, installCount())
        acquired.handle.close()
    }

    @Test
    fun `a second provider reuses the verified content without installing again`() {
        val script = writeInstaller()
        acquired(provider(script)).handle.close()

        val reused = acquired(provider(script))

        assertEquals(1, installCount(), "the installer must not run for content already verified")
        reused.handle.close()
    }

    @Test
    fun `an unapproved source is refused before the installer runs`() {
        val script = writeInstaller()
        val unapproved = catalogue(source = "https://unapproved.example/probe.tgz")

        val reason = assertInstanceOf<ToolRefusal.SourceNotApproved>(refused(provider(script, unapproved)))

        assertEquals("https://unapproved.example/probe.tgz", reason.source)
        assertEquals(0, installCount())
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
    }

    @Test
    fun `a backend outside the allowed list is refused before the installer runs`() {
        val script = writeInstaller()
        val otherBackend = catalogue(backend = "other")

        assertInstanceOf<ToolRefusal.BackendNotAllowed>(refused(provider(script, otherBackend)))
        assertEquals(0, installCount())
    }

    @Test
    fun `a recipe for another platform is refused as incompatible`() {
        val script = writeInstaller()

        val reason = refused(provider(script, platform = ToolPlatform("macos-arm64")))

        val incompatible = assertInstanceOf<ToolRefusal.IncompatiblePlatform>(reason)
        assertEquals("linux-x64", incompatible.required)
        assertEquals("macos-arm64", incompatible.actual)
        assertEquals(0, installCount())
    }

    @Test
    fun `offline mode reuses present content and refuses absent content without installing`() {
        val script = writeInstaller()
        acquired(provider(script)).handle.close()

        acquired(provider(script, offline = true)).handle.close()
        assertEquals(1, installCount())

        toolsRoot.resolve("probe").toFile().deleteRecursively()
        assertInstanceOf<ToolRefusal.OfflineUnavailable>(refused(provider(script, offline = true)))
        assertEquals(1, installCount(), "offline mode must never fall back to the installer")
    }

    @Test
    fun `content changed after installation is refused on reuse and not reinstalled`() {
        val script = writeInstaller()
        acquired(provider(script)).handle.close()
        val executable = toolsRoot.resolve("probe").resolve("1").resolve("bin").resolve("probe")
        Files.writeString(executable, "#!/bin/sh\necho tampered\n")

        assertInstanceOf<ToolRefusal.InvalidDescriptor>(refused(provider(script)))
        assertEquals(1, installCount())
    }

    @Test
    fun `present content that disagrees with the lock is refused on reuse`() {
        val script = writeInstaller()
        val release = acquired(provider(script)).handle.materialization.release
        Files.writeString(lockFile, Files.readString(lockFile).replace(release.digest.value, "sha256:tampered"))

        val reason = assertInstanceOf<ToolRefusal.ContentMismatch>(refused(provider(script)))
        assertEquals(Digest("sha256:tampered"), reason.expected)
        assertEquals(release.digest, reason.actual)
        assertEquals(1, installCount())
    }

    @Test
    fun `a failing installer publishes nothing`() {
        val script = writeInstaller(InstallerMode.FAILING)

        val reason = assertInstanceOf<ToolRefusal.InstallationFailed>(refused(provider(script)))

        assertTrue(reason.message.contains("probe"))
        assertEquals(1, installCount())
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
        assertTrue(Files.list(toolsRoot).use { stream -> stream.count() == 0L })
    }

    @Test
    fun `an installer that overruns its time is stopped and publishes nothing`() {
        val script = writeInstaller(InstallerMode.SLEEPING)
        val limits = generousLimits().copy(timeoutSeconds = 1)

        val reason = assertInstanceOf<ToolRefusal.InstallationTimedOut>(refused(provider(script, limits = limits)))

        assertEquals(1L, reason.timeoutSeconds)
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
    }

    @Test
    fun `an installer that floods its output trips the quota`() {
        val script = writeInstaller(InstallerMode.NOISY)
        val limits = generousLimits().copy(maxOutputBytes = 512)

        val reason = assertInstanceOf<ToolRefusal.InstallationFailed>(refused(provider(script, limits = limits)))

        assertTrue(reason.detail.contains("output exceeded"), reason.detail)
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
    }

    @Test
    fun `a tree that links outside itself is refused as not relocatable`() {
        val script = writeInstaller(InstallerMode.ESCAPING)

        assertInstanceOf<ToolRefusal.NotRelocatable>(refused(provider(script)))
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
    }

    @Test
    fun `an absolute shim inside the payload is relativized and the tree installs whole`() {
        // The payload is verified at its staging path and then moved into place; an absolute
        // shim left as the installer wrote it would name the staging path from its new root
        // and fail verification there. Relativized before verification, the same tree
        // installs, verifies at its final root, and is reused without installing again.
        val script = writeInstaller(InstallerMode.ABSOLUTE_SHIM)

        val acquired = acquired(provider(script))

        val installation = toolsRoot.resolve("probe").resolve("1")
        val shim = installation.resolve(".mise-bins").resolve("probe")
        assertTrue(Files.isSymbolicLink(shim), "the installed tree carries no shim link at $shim")
        val target = Files.readSymbolicLink(shim)
        assertFalse(target.isAbsolute, "the installed shim still names an absolute staging path: $target")
        assertTrue(Files.isExecutable(shim), "the installed shim does not resolve inside the tree")
        val manifest = Files.readString(installation.resolve("manifest.json"))
        assertFalse(
            manifest.contains(".staging-"),
            "the installed manifest still names the staging payload:\n$manifest",
        )
        acquired.handle.close()

        val reused = acquired(provider(script))
        assertEquals(1, installCount(), "the installer must not run for content already verified")
        reused.handle.close()
    }

    @Test
    fun `content other than the pinned digest is refused and not published`() {
        val script = writeInstaller()
        val pinnedProvider = provider(script)
        val reason = assertInstanceOf<ToolAcquisition.Refused>(
            pinnedProvider.acquire(requirement(digest = "sha256:other")),
        ).reason

        val mismatch = assertInstanceOf<ToolRefusal.ContentMismatch>(reason)
        assertEquals(Digest("sha256:other"), mismatch.expected)
        assertFalse(Files.exists(toolsRoot.resolve("probe")))
    }

    @Test
    fun `a cancelled acquisition never starts the installer`() {
        val script = writeInstaller()

        assertInstanceOf<ToolRefusal.InstallationCancelled>(
            refused(provider(script, cancelled = { true })),
        )
        assertEquals(0, installCount())
    }

    @Test
    fun `an installer reporting a different version than the pinned one is refused`() {
        val script = writeInstaller()

        assertInstanceOf<ToolRefusal.InstallerUnavailable>(
            refused(provider(script, pinned = "2000.0.0")),
        )
        assertEquals(0, installCount())
    }

    @Test
    fun `a seeded installer lock installs in locked mode`() {
        val script = writeInstaller()
        val seed = temp.resolve("mise.lock")
        Files.writeString(seed, "# seeded\n")

        acquired(provider(script, seededLock = seed)).handle.close()

        assertTrue(Files.readString(arguments).contains("--locked"))
        assertEquals(1, installCount())
    }

    @Test
    fun `the installer runs under the pinned installer's paranoid switch`() {
        val script = writeInstaller()

        acquired(provider(script)).handle.close()

        assertEquals("MISE_PARANOID=1\n", Files.readString(installerEnvironment))
    }

    @Test
    fun `two writers healing different tools under a barrier keep both entries`() {
        val script = writeInstaller()
        placeTree("tool-a", "sha256:aaaa")
        placeTree("tool-b", "sha256:bbbb")
        val providers = listOf(
            provider(script, catalogueFor("tool-a")),
            provider(script, catalogueFor("tool-b")),
        )
        val requirements = listOf(ToolRequirement("tool-a", "1"), ToolRequirement("tool-b", "1"))

        val results = acquireOnBarrier(providers, requirements)

        results.forEach { result ->
            assertInstanceOf<ToolAcquisition.Acquired>(result).handle.close()
        }
        assertEquals(setOf("tool-a", "tool-b"), loadedLockNames().toSet())
        assertEquals(0, installCount(), "healing a present release must not run the installer")
    }

    @Test
    fun `a lock entry written during installation stands beside the installed entry`() {
        val concurrent = lockJson(lockEntryJson("other", "linux-x64", "sha256:other"))
        val script = writeInstaller(concurrentLockJson = concurrent)

        acquired(provider(script)).handle.close()

        assertEquals(setOf("probe", "other"), loadedLockNames().toSet())
        assertEquals(1, installCount())

        acquired(provider(script)).handle.close()
        assertEquals(1, installCount(), "the second correct use must not install again")
    }

    @Test
    fun `a conflicting entry written during installation is detected and kept`() {
        val concurrent = lockJson(lockEntryJson("probe", "linux-x64", "sha256:concurrent"))
        val script = writeInstaller(concurrentLockJson = concurrent)
        val provider = provider(script)

        val reason = assertInstanceOf<ToolAcquisition.Refused>(provider.acquire(requirement())).reason

        val mismatch = assertInstanceOf<ToolRefusal.ContentMismatch>(reason)
        assertEquals(Digest("sha256:concurrent"), mismatch.expected)
        val lock = assertInstanceOf<LockLoad.Loaded>(ToolCatalogueFile.loadLock(lockFile)).lock
        assertEquals(listOf(Digest("sha256:concurrent")), lock.entries.map { it.digest })
        assertEquals(1, installCount())
    }

    @Test
    fun `offline consumption creates no pin and installs nothing`() {
        val script = writeInstaller()
        placeTree("probe", "sha256:present")

        acquired(provider(script, offline = true)).handle.close()

        assertFalse(Files.exists(lockFile), "offline consumption must not create a lock pin by discovery")
        assertEquals(0, installCount())

        acquired(provider(script, offline = true)).handle.close()
        assertFalse(Files.exists(lockFile))
        assertEquals(0, installCount())
    }

    @Test
    fun `offline consumption refuses a pin that disagrees and writes nothing`() {
        val script = writeInstaller()
        placeTree("probe", "sha256:present")
        Files.writeString(lockFile, lockJson(lockEntryJson("probe", "linux-x64", "sha256:pinned")))
        val before = Files.readString(lockFile)

        assertInstanceOf<ToolRefusal.ContentMismatch>(refused(provider(script, offline = true)))

        assertEquals(before, Files.readString(lockFile))
        assertEquals(0, installCount())
    }

    @Test
    fun `an installation manifested for another platform is refused instead of pinned`() {
        val script = writeInstaller()
        acquired(provider(script)).handle.close()
        Files.delete(lockFile)

        val foreign = provider(script, catalogue(platform = ToolPlatform("macos-arm64")), platform = ToolPlatform("macos-arm64"))
        val reason = assertInstanceOf<ToolAcquisition.Refused>(foreign.acquire(requirement())).reason

        val incompatible = assertInstanceOf<ToolRefusal.IncompatiblePlatform>(reason)
        assertEquals("linux-x64", incompatible.required)
        assertEquals("macos-arm64", incompatible.actual)
        assertFalse(Files.exists(lockFile), "foreign-platform content must not be pinned under this platform")
        assertEquals(1, installCount())
    }

    @Test
    fun `content locked only for another platform is not pinned under this platform`() {
        val script = writeInstaller()
        placeTree("probe", "sha256:shared")
        Files.writeString(lockFile, lockJson(lockEntryJson("probe", "macos-arm64", "sha256:shared")))

        val reason = refused(provider(script))

        val incompatible = assertInstanceOf<ToolRefusal.IncompatiblePlatform>(reason)
        assertEquals("macos-arm64", incompatible.required)
        assertEquals("linux-x64", incompatible.actual)
        assertEquals(listOf("probe"), loadedLockNames())
        val lock = assertInstanceOf<LockLoad.Loaded>(ToolCatalogueFile.loadLock(lockFile)).lock
        assertEquals(ToolPlatform("macos-arm64"), lock.entries.single().platform)
        assertEquals(0, installCount())
    }

    @Test
    fun `a lock that cannot be excluded refuses the heal and keeps the previous lock`() {
        val script = writeInstaller()
        placeTree("probe", "sha256:present")
        Files.writeString(lockFile, lockJson(lockEntryJson("other", "linux-x64", "sha256:other")))
        val before = Files.readString(lockFile)
        Files.createDirectories(lockFile.resolveSibling(lockFile.fileName.toString() + ".lock"))

        assertInstanceOf<ToolRefusal.InstallationFailed>(refused(provider(script)))

        assertEquals(before, Files.readString(lockFile))
        assertEquals(listOf("other"), loadedLockNames())
        assertEquals(0, installCount())
    }
}
