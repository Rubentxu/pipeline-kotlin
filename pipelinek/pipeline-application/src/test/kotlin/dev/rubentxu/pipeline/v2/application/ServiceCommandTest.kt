package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.durable.environment.EnvironmentConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * The argv of a supervised child, decided from the run policy and the
 * inputs of the run alone.
 *
 * ## The guarantee under trial
 *
 * That the order of the argv never moves, that the archive options come
 * first and a child is never told to map an archive and to write one at
 * the same time, and that no value of the configuration and no broker
 * token is ever an element of the argv: the argv names the snapshot files
 * and the broker directories, and the values stay in those files.
 *
 * ## The capacity this serves
 *
 * Whoever starts a run through the supervisor gets the child the launch
 * asked for: the same JVM, the same classpath, the same fresh-run flags,
 * in the same order, whether the run carries snapshots, brokers, stash
 * imports or a workspace — or none of them.
 *
 * ## Why a table and no infrastructure
 *
 * The decision reads nothing and launches nothing: every row builds the
 * inputs by hand, asks for the argv and compares it whole. A row that
 * moved one element, dropped one option or added one value turns red
 * without a process, a file or a clock being involved.
 */
class ServiceCommandTest {

    private val policy = ServiceRunPolicy(
        eventStore = "/tmp/store.db",
        controlRoot = "/tmp/control",
        deadlineMillis = 60_000L,
        allowNetwork = false,
    )

    private fun command(sharedArchive: String? = null): ServiceCommand = ServiceCommand(
        javaBinary = "/usr/bin/java",
        classpath = "/tmp/cp",
        mainClass = "MainKt",
        sharedArchive = sharedArchive,
    )

    private fun inputs(
        placement: Placement = Placement.Isolated,
        policy: ServiceRunPolicy = this.policy,
        archiveRole: ArchiveRole = ArchiveRole.None,
        runConfig: Path? = null,
        runInputs: Path? = null,
        credentialBroker: Path? = null,
        toolBroker: Path? = null,
        stashImports: List<Path> = emptyList(),
        environmentCatalogue: Path? = null,
    ): ServiceCommandInputs = ServiceCommandInputs(
        script = Path.of("/scripts/build.kts"),
        placement = placement,
        correlationId = "corr-1",
        policy = policy,
        archiveRole = archiveRole,
        runConfig = runConfig,
        runInputs = runInputs,
        credentialBroker = credentialBroker,
        toolBroker = toolBroker,
        stashImports = stashImports,
        environmentCatalogue = environmentCatalogue,
    )

    private fun baseArgv(): List<String> = listOf(
        "/usr/bin/java",
        "-cp",
        "/tmp/cp",
        "MainKt",
        "run",
        "--db",
        "/tmp/store.db",
        "--control-root",
        "/tmp/control",
        "--format",
        "jsonl",
        "--rerun",
        "--correlation-id",
        "corr-1",
    )

    @Test
    fun `a plain run is the argv it always was`() {
        assertEquals(
            baseArgv() + listOf("--isolated", "/scripts/build.kts"),
            command().argvFor(inputs()),
            "no option is invented for a run that was given nothing",
        )
    }

    @Test
    fun `the network and the workspace travel in their order`() {
        assertEquals(
            baseArgv() + listOf("--allow-network", "--workspace", "/ws", "/scripts/build.kts"),
            command().argvFor(
                inputs(
                    placement = Placement.of(Path.of("/ws")),
                    policy = policy.copy(allowNetwork = true),
                ),
            ),
            "the network flag precedes the placement, and the script is last",
        )
    }

    @Test
    fun `a child that only reads the archive maps it, first`() {
        val argv = command(sharedArchive = "/shared.jsa").argvFor(
            inputs(archiveRole = ArchiveRole.Mapping("/shared.jsa")),
        )

        assertEquals("-XX:SharedArchiveFile=/shared.jsa", argv[1], "the archive option is the first JVM option")
        assertFalse(argv.any { it.startsWith("-XX:ArchiveClassesAtExit=") }, "a reader writes nothing: $argv")
    }

    @Test
    fun `the child that writes the archive does not map it`() {
        val training = Path.of("/train.jsa")
        val argv = command(sharedArchive = "/shared.jsa").argvFor(
            inputs(archiveRole = command(sharedArchive = "/shared.jsa").archiveRoleFor(training)),
        )

        assertEquals("-XX:ArchiveClassesAtExit=/train.jsa", argv[1], "the writing child is told to write, first")
        assertFalse(
            argv.any { it.startsWith("-XX:SharedArchiveFile=") },
            "a JVM told to map and to write at the same time refuses to start: $argv",
        )
        assertEquals(ArchiveRole.Training(training), ArchiveRole.resolve("/shared.jsa", training))
        assertEquals(ArchiveRole.Mapping("/shared.jsa"), ArchiveRole.resolve("/shared.jsa", null))
        assertEquals(ArchiveRole.Training(training), ArchiveRole.resolve(null, training))
        assertEquals(ArchiveRole.None, ArchiveRole.resolve(null, null))
    }

    @Test
    fun `every option of a full run keeps its place`() {
        val argv = command(sharedArchive = "/shared.jsa").argvFor(
            inputs(
                placement = Placement.Workspace(Path.of("/ws")),
                policy = policy.copy(allowNetwork = true),
                archiveRole = ArchiveRole.Mapping("/shared.jsa"),
                runConfig = Path.of("/snap/config"),
                runInputs = Path.of("/snap/params"),
                credentialBroker = Path.of("/brokers/cred"),
                toolBroker = Path.of("/brokers/tool"),
                stashImports = listOf(Path.of("/stash/a"), Path.of("/stash/b")),
                environmentCatalogue = Path.of("/catalogue"),
            ),
        )

        assertEquals(
            listOf("/usr/bin/java", "-XX:SharedArchiveFile=/shared.jsa") +
                listOf("-D${EnvironmentConfiguration.CATALOGUE_PROPERTY}=/catalogue") +
                baseArgv().drop(1) +
                listOf(
                    "--allow-network",
                    "--run-config",
                    "/snap/config",
                    "--run-inputs",
                    "/snap/params",
                    "--credential-broker",
                    "/brokers/cred",
                    "--tool-broker",
                    "/brokers/tool",
                    "--stash-import",
                    "/stash/a",
                    "--stash-import",
                    "/stash/b",
                    "--workspace",
                    "/ws",
                    "/scripts/build.kts",
                ),
            argv,
            "moving one element of this list is a different argv than the one the launch asked for",
        )
    }

    @Test
    fun `no configuration value and no broker token rides in the argv`() {
        val argv = command().argvFor(
            inputs(
                runConfig = Path.of("/snap/config"),
                runInputs = Path.of("/snap/params"),
                credentialBroker = Path.of("/brokers/cred"),
                toolBroker = Path.of("/brokers/tool"),
            ),
        )

        assertEquals("/snap/config", argv[argv.indexOf("--run-config") + 1], "the snapshot is named by its path")
        assertEquals("/brokers/cred", argv[argv.indexOf("--credential-broker") + 1], "the broker is named by its directory")
        assertTrue(
            argv.none { it.contains("token") || it.contains("secret") || it.contains("password") },
            "the argv names places, never the values held in them: $argv",
        )
        assertEquals(
            baseArgv().size + 8 + 2,
            argv.size,
            "each broker and snapshot adds exactly its option and its path, nothing else: $argv",
        )
    }
}
