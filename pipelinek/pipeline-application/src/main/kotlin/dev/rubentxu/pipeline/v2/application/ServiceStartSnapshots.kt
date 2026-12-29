package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

/**
 * The door the snapshots of a start are published through.
 *
 * ## What a publication is
 *
 * One typed act, not two private writes: the configuration the child reads
 * and the parameters it checks are published together, in the supervision's
 * own directory, before the child is launched. The caller that settles the
 * launch —the slot, the claim and the broker— stays the caller: this door
 * knows nothing of ownership, of a supervisor, or of a process. It receives
 * the typed values and answers with the typed outcome, and a refusal is
 * settled by whoever owns the launch, exactly as it was when the writes
 * lived inside the preparation.
 *
 * ## The order of the writes is the contract
 *
 * A configuration the client gave is written first, the parameters second,
 * and the record of a run given no configuration last: the refusal the
 * client sees names what the client ASKED for. A client that sent only
 * parameters is told that its parameters could not be written, not that a
 * configuration it never sent could not.
 *
 * The configuration is recorded for EVERY run and the parameters only for
 * a run that was given some: the configuration is what the door answers
 * about, and a record that exists only when there is something to record
 * cannot say that there was nothing. Whether the child is GIVEN the
 * configuration snapshot is the caller's decision, and it is made from the
 * values, not from the existence of the file.
 *
 * ## Why the names the request declared sensitive are ABSENT
 *
 * Because the parameters file outlives the delivery: it rests in the
 * supervision's directory after the child has read it, and a value that
 * rests there in clear is a value published to whoever can read that
 * directory. A sensitive name is therefore excluded —absent, not replaced
 * by a marker— because a marker would be delivered to the child AS the
 * value. No name is invented and none is guessed: only the names the
 * request declared are excluded, and a request that declares none writes
 * the snapshot byte for byte as it always did. The values were already
 * checked whole before this point; excluding a name from the file does not
 * weaken that check.
 */
internal interface ServiceStartSnapshots {

    /**
     * What one publication carries.
     *
     * @property directory the supervision's own directory, where both files are written.
     * @property effective the configuration the child is given and, when a provider took
     *   part, where each key came from.
     * @property delivered the parameter values the client delivered.
     * @property sensitiveParameters the names whose values must not be persisted.
     */
    data class Publication(
        val directory: Path,
        val effective: EffectiveConfiguration,
        val delivered: Map<String, String>,
        val sensitiveParameters: List<String>,
    )

    /**
     * Publishes both snapshots, or answers with the refusal of the one that could not be
     * written. Never launches anything and never settles any reservation.
     */
    fun publish(publication: Publication): SnapshotsOutcome
}

/**
 * The publication of the snapshots as files, with the recipes the product already uses.
 *
 * The documents are the existing ones —[runConfigurationDocument] for the configuration and
 * [writeRunInputsSnapshot] for the parameters— so the writer and the readers in the child
 * keep agreeing on the shape without sharing a mutable thing. Each file is created with the
 * mode it will keep, filled, and moved into place atomically: a file created and only then
 * chmod'ed would exist for a window with the mode of the umask and its content inside.
 *
 * A snapshot that cannot be written stops the run, because a run whose values do not exist
 * is a run that cannot be promised: the child that does not receive them cannot check them
 * against the declaration. This class only ANSWERS with that refusal; giving the slot back
 * and releasing the key belongs to the launch's ownership, settled by the caller.
 */
internal class FileServiceStartSnapshots : ServiceStartSnapshots {

    override fun publish(publication: ServiceStartSnapshots.Publication): SnapshotsOutcome {
        val directory = publication.directory
        val effective = publication.effective
        val given = if (effective.configuration.isEmpty) null else writeConfiguration(directory, effective)
        if (given is ConfigurationSnapshotOutcome.Refused) return SnapshotsOutcome.Refused(given.refusal)
        val parametersSnapshot = when (
            val outcome = writeInputs(directory, publication.delivered, publication.sensitiveParameters)
        ) {
            is SnapshotOutcome.None -> null
            is SnapshotOutcome.Written -> outcome.path
            is SnapshotOutcome.Refused -> return SnapshotsOutcome.Refused(outcome.refusal)
        }
        val configurationSnapshot = when (val outcome = given ?: writeConfiguration(directory, effective)) {
            is ConfigurationSnapshotOutcome.Written -> outcome.path
            is ConfigurationSnapshotOutcome.Refused -> return SnapshotsOutcome.Refused(outcome.refusal)
        }
        return SnapshotsOutcome.Written(configurationSnapshot, parametersSnapshot)
    }

    /**
     * The snapshot of the configuration at its name inside [directory].
     *
     * It has no "nothing to write" case: the configuration of a run is recorded for every
     * run, and a run that was given nothing is recorded as a run that was given nothing.
     */
    private fun writeConfiguration(directory: Path, effective: EffectiveConfiguration): ConfigurationSnapshotOutcome {
        val path = directory.resolve(ServiceRunSupervisor.RUN_CONFIG_NAME)
        return try {
            writeConfigurationDocument(path, effective)
            ConfigurationSnapshotOutcome.Written(path)
        } catch (failure: Exception) {
            ConfigurationSnapshotOutcome.Refused(
                ServiceRefusal.RunConfigurationRefused(
                    "the-configuration-cannot-be-written",
                    "the snapshot of the configuration could not be written, and a run whose " +
                        "configuration does not exist is a run that cannot be promised: " +
                        (failure.message ?: failure.javaClass.simpleName),
                ),
            )
        }
    }

    /** The snapshot of the parameters at its name inside [directory], or nothing to write. */
    private fun writeInputs(
        directory: Path,
        delivered: Map<String, String>,
        sensitiveParameters: List<String>,
    ): SnapshotOutcome {
        val sensitive = sensitiveParameters.toSet()
        val persisted = delivered.filterKeys { it !in sensitive }
        if (persisted.isEmpty()) return SnapshotOutcome.None
        val path = directory.resolve(ServiceRunSupervisor.RUN_INPUTS_NAME)
        return try {
            writeRunInputsSnapshot(path, persisted)
            SnapshotOutcome.Written(path)
        } catch (failure: Exception) {
            SnapshotOutcome.Refused(
                ServiceRefusal.ParametersRefused(
                    "the-parameters-cannot-be-written",
                    "the snapshot of the parameters could not be written, and a run that does not " +
                        "receive the parameters it was asked for is not a run that can be " +
                        "promised: " + (failure.message ?: failure.javaClass.simpleName),
                ),
            )
        }
    }

    /**
     * Writes the snapshot of the [effective] configuration at [path], visible only at its
     * final mode.
     *
     * The file holds the schema of the document and the values, and —only when a provider
     * took part— the provenance of every key. It is a document the CHILD reads, and the
     * child re-validates it: the disk is not an authority, and a file the service wrote is
     * still a file on the disk.
     */
    private fun writeConfigurationDocument(path: Path, effective: EffectiveConfiguration) {
        val directory = checkNotNull(path.parent) { "the snapshot has no directory" }
        val document = runConfigurationDocument(effective.configuration.values, effective.provenance)
        val temporary = Files.createTempFile(directory, ServiceRunSupervisor.RUN_CONFIG_NAME, ".tmp")
        try {
            Files.setPosixFilePermissions(
                temporary,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            Files.writeString(temporary, document.toString())
            try {
                Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

/**
 * The two files the child reads before it runs.
 *
 * They are published together because they are published at the same moment and for the
 * same reason: the child cannot check the values of the parameters, nor compose the
 * environment, without a file to read.
 */
internal sealed interface SnapshotsOutcome {

    /**
     * The files are written.
     *
     * The configuration file is there for every run —a run given nothing is recorded as a
     * run given nothing— and the parameters file is null when the run was given nothing to
     * persist: no parameters, or every delivered name declared sensitive.
     */
    data class Written(
        /** The file with the configuration. */
        val configuration: Path,
        /** The file with the parameters, or null when there was none to write. */
        val parameters: Path?,
    ) : SnapshotsOutcome

    /** One of the files could not be written, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : SnapshotsOutcome
}

/** What writing the snapshot of the parameters came to. */
internal sealed interface SnapshotOutcome {

    /** The document was not written, because the run was given nothing to persist. */
    data object None : SnapshotOutcome

    /** The snapshot is at [path]. */
    data class Written(val path: Path) : SnapshotOutcome

    /** The snapshot could not be written, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : SnapshotOutcome
}

/**
 * What writing the snapshot of the CONFIGURATION came to.
 *
 * It has no "nothing to write" case: the configuration of a run is recorded for every run.
 */
internal sealed interface ConfigurationSnapshotOutcome {

    /** The snapshot is at [path]. */
    data class Written(val path: Path) : ConfigurationSnapshotOutcome

    /** The snapshot could not be written, and the refusal says why. */
    data class Refused(val refusal: ServiceRefusal) : ConfigurationSnapshotOutcome
}
