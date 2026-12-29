package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.runtime.RunConfiguration
import dev.rubentxu.pipeline.v2.runtime.RunConfigurationOutcome
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * The snapshots of a start, published through their own door.
 *
 * ## The guarantees under trial
 *
 *  - a run given nothing still records an empty configuration, and has no parameters file;
 *  - the configuration reaches its file private to its owner, readable by the reader the
 *    child uses, with the provenance it was given;
 *  - a name the request declared sensitive is ABSENT from the parameters file —neither its
 *    name nor its value—, and a run whose every parameter is sensitive has no file at all;
 *  - a snapshot that cannot be written is a typed refusal that names what the client asked
 *    for: its configuration first, its parameters second, the record last.
 *
 * None of this needs a supervisor, a registry, a port or a process: the publication is
 * asked directly, and what it answers is read back from the directory it wrote in.
 */
class ServiceStartSnapshotsTest {

    private val snapshots = FileServiceStartSnapshots()

    @Test
    fun `a run given nothing records an empty configuration and no parameters`(@TempDir root: Path) {
        val written = written(snapshots.publish(publication(root)))

        assertTrue(Files.exists(written.configuration), "the record of the run is written")
        assertEquals(
            emptyMap<String, String>(),
            RunConfigurationReader.read(written.configuration.toString()).values,
            "the record says that the run was given no configuration",
        )
        assertNull(written.parameters, "nothing was delivered, and nothing is published")
        assertFalse(
            Files.exists(root.resolve(ServiceRunSupervisor.RUN_INPUTS_NAME)),
            "no parameters file rests in the directory",
        )
    }

    @Test
    fun `the configuration reaches its file as a private document`(@TempDir root: Path) {
        val written = written(
            snapshots.publish(publication(root, configuration = mapOf("BUILD_PROFILE" to "release"))),
        )

        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(written.configuration),
            "the snapshot is readable by its owner and by nobody else",
        )
        assertEquals(
            mapOf("BUILD_PROFILE" to "release"),
            RunConfigurationReader.read(written.configuration.toString()).values,
            "the reader of the child reads back the values that were published",
        )
        assertNull(written.parameters, "no parameters were delivered")
    }

    @Test
    fun `a parameter declared sensitive is absent from the snapshot`(@TempDir root: Path) {
        val written = written(
            snapshots.publish(
                publication(
                    root,
                    delivered = mapOf("dryRun" to "true", "apiToken" to "s3cr3t-value"),
                    sensitiveParameters = listOf("apiToken"),
                ),
            ),
        )

        val parameters = checkNotNull(written.parameters)
        val text = Files.readString(parameters)
        assertFalse(text.contains("s3cr3t-value"), "the sensitive value is not in clear on the disk")
        assertFalse(text.contains("apiToken"), "the sensitive name is not in the snapshot either")
        assertEquals(
            mapOf("dryRun" to "true"),
            RunInputsReader.read(parameters.toString()),
            "the values that were not declared sensitive reach the child intact",
        )
    }

    @Test
    fun `a run whose every parameter is sensitive publishes no parameters`(@TempDir root: Path) {
        val written = written(
            snapshots.publish(
                publication(
                    root,
                    delivered = mapOf("dryRun" to "true"),
                    sensitiveParameters = listOf("dryRun"),
                ),
            ),
        )

        assertNull(written.parameters, "nothing remains to persist, and nothing is published")
        assertFalse(
            Files.exists(root.resolve(ServiceRunSupervisor.RUN_INPUTS_NAME)),
            "no parameters file rests in the directory",
        )
    }

    @Test
    fun `a configuration that cannot be written is a typed refusal`(@TempDir root: Path) {
        // The directory of the publication is a FILE, so no snapshot can be written in it.
        val notADirectory = root.resolve("not-a-directory").also { Files.writeString(it, "not a directory") }

        val refusal = refusalOf(
            snapshots.publish(publication(notADirectory, configuration = mapOf("BUILD_PROFILE" to "release"))),
        )

        val refused = assertInstanceOf(ServiceRefusal.RunConfigurationRefused::class.java, refusal)
        assertEquals("the-configuration-cannot-be-written", refused.reason)
    }

    @Test
    fun `the refusal names the parameters when the record cannot be written either`(@TempDir root: Path) {
        // The run was given parameters and no configuration: the record of nothing would
        // be written last, so the client is told about its parameters and nothing else.
        val notADirectory = root.resolve("not-a-directory").also { Files.writeString(it, "not a directory") }

        val refusal = refusalOf(
            snapshots.publish(publication(notADirectory, delivered = mapOf("dryRun" to "true"))),
        )

        val refused = assertInstanceOf(ServiceRefusal.ParametersRefused::class.java, refusal)
        assertEquals("the-parameters-cannot-be-written", refused.reason)
    }

    @Test
    fun `the provenance travels into the configuration snapshot`(@TempDir root: Path) {
        val provenance = RunConfigurationProvenance(
            provider = "vault",
            revision = "rev-7",
            sourceDigest = "digest-of-the-answer",
            origins = mapOf(
                "REGION" to RunConfigurationOrigin(RunConfigurationReader.ORIGIN_PROVIDER, "string"),
            ),
        )
        val written = written(
            snapshots.publish(
                publication(root, configuration = mapOf("REGION" to "eu"), provenance = provenance),
            ),
        )

        val described = RunConfigurationReader.describe(written.configuration)
        assertEquals("vault", described.provider, "the snapshot says which provider took part")
        assertEquals("rev-7", described.revision, "the snapshot says which revision answered")
        assertEquals(
            listOf(RunConfigurationEntry("REGION", RunConfigurationReader.ORIGIN_PROVIDER, "string")),
            described.entries,
            "the snapshot says where each key came from, without a value",
        )
    }

    /** The publication of a run in [directory], given only what each row declares. */
    private fun publication(
        directory: Path,
        configuration: Map<String, String> = emptyMap(),
        provenance: RunConfigurationProvenance? = null,
        delivered: Map<String, String> = emptyMap(),
        sensitiveParameters: List<String> = emptyList(),
    ): ServiceStartSnapshots.Publication = ServiceStartSnapshots.Publication(
        directory = directory,
        effective = EffectiveConfiguration(configurationOf(configuration), provenance),
        delivered = delivered,
        sensitiveParameters = sensitiveParameters,
    )

    /** The configuration [values] form, which the rows of this class only ever pass legal. */
    private fun configurationOf(values: Map<String, String>): RunConfiguration =
        when (val outcome = RunConfiguration.of(values)) {
            is RunConfigurationOutcome.Accepted -> outcome.configuration
            is RunConfigurationOutcome.Refused -> error("the configuration was refused: ${outcome.refusal.reason}")
        }

    /** The written files of a publication that was expected to write them. */
    private fun written(outcome: SnapshotsOutcome): SnapshotsOutcome.Written =
        assertInstanceOf(SnapshotsOutcome.Written::class.java, outcome)

    /** The refusal of a publication that was expected to refuse. */
    private fun refusalOf(outcome: SnapshotsOutcome): ServiceRefusal =
        assertInstanceOf(SnapshotsOutcome.Refused::class.java, outcome).refusal
}
