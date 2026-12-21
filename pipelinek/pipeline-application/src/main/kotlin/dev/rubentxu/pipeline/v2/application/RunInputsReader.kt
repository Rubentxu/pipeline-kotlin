package dev.rubentxu.pipeline.v2.application

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Reads the snapshot of the PARAMETERS of a run.
 *
 * ## What the snapshot is
 *
 * A document the SERVICE wrote in the supervision's own directory, with the values the
 * client delivered and the schema of the document in it. The child reads it once, at its
 * start, and checks the values against the DECLARATION of the script —which is the truth,
 * because the child compiles the script.
 *
 * ## Why the reader does NOT check the values against a declaration
 *
 * Because the reader does not have one: the declaration of the script is a product of the
 * compilation, and the compilation happens in the child. The reader checks the SHAPE of the
 * document —the schema it claims and the shape of its values— and the rules of the values
 * are applied afterwards, against the declaration that the compilation produced.
 *
 * ## Why the reader FAILS CLOSED
 *
 * Because a run that was given parameters and did not get them is a run that ran with
 * values nobody delivered. The refusal is the product's own: exit code 2, the code of an
 * argument that was not understood, because that is what a snapshot that cannot be read is.
 *
 * ## Why the refusal is PRINTED where it is decided
 *
 * Because the branch that owns the run turns a refusal into an exit code and prints
 * nothing: a refusal that does not print itself reaches the operator as the code 2 and an
 * empty stderr, which says that something failed and not what.
 */
internal object RunInputsReader {

    /** The schema the snapshot carries. */
    const val SCHEMA: String = "pipelinek.runinputs/1"

    /**
     * The values [path] carries, or the refusal that there are none.
     *
     * A `null` [path] is the set of values that carries nothing, and it is NOT a refusal: a
     * run that was given no parameters is the run that always was.
     *
     * A snapshot this build cannot read is refused WHERE IT IS DECIDED: the reason is
     * printed by [ParameterRefusal] before the refusal unwinds, because the branch that
     * owns the run turns a refusal into an exit code and prints nothing.
     */
    fun read(path: String?): Map<String, String> {
        if (path == null) return emptyMap()
        return readValues(of(Path.of(path)))
    }

    /**
     * The values a RECORDED snapshot carries, or the refusal of that snapshot.
     *
     * The durable writer always writes the values field, even when the map is empty, so a
     * modern recorded file without it is an incomplete entry, not an empty set of values:
     * absence is refused here instead of being read as the run that delivered nothing.
     */
    fun readRecorded(file: Path): Map<String, String> = readValues(of(file, requireValues = true))

    private fun readValues(outcome: RunInputsSnapshotOutcome): Map<String, String> {
        return when (outcome) {
            is RunInputsSnapshotOutcome.Accepted -> outcome.values
            is RunInputsSnapshotOutcome.Refused -> ParameterRefusal.againstSnapshot(outcome.refusal)
        }
    }

    /**
     * The values the snapshot at [file] carries, or the refusal of that snapshot.
     *
     * The refusal is a TYPED answer and it names the rule that broke: the schema the
     * snapshot does not speak, the file that cannot be read, a file that is not a document
     * this build reads, or a snapshot that carries no set of values.
     *
     * ## What the refusal does NOT carry
     *
     * The CONTENT of the snapshot: neither the values it delivers nor the schema it
     * speaks. The refusal carries the word of the rule and the file the operator has to
     * fix, and the content of the document stays inside the document.
     */
    fun of(file: Path): RunInputsSnapshotOutcome = of(file, requireValues = false)

    private fun of(file: Path, requireValues: Boolean): RunInputsSnapshotOutcome {
        val text = try {
            Files.readString(file)
        } catch (failure: Exception) {
            return RunInputsSnapshotOutcome.Refused(
                RunInputsSnapshotRefusal.TheSnapshotCannotBeRead(
                    path = file.toString(),
                    why = failure.javaClass.simpleName,
                ),
            )
        }
        val document = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return RunInputsSnapshotOutcome.Refused(
            RunInputsSnapshotRefusal.TheSnapshotIsNotADocumentThisBuildReads(file.toString()),
        )
        if (document.text("schema") != SCHEMA) {
            return RunInputsSnapshotOutcome.Refused(
                RunInputsSnapshotRefusal.TheSnapshotSpeaksAnotherSchema(file.toString()),
            )
        }
        if (requireValues && "values" !in document) {
            return RunInputsSnapshotOutcome.Refused(
                RunInputsSnapshotRefusal.TheSnapshotCarriesNoValues(file.toString()),
            )
        }
        val values = document.values()
            ?: return RunInputsSnapshotOutcome.Refused(
                RunInputsSnapshotRefusal.TheSnapshotCarriesNoValues(file.toString()),
            )
        return RunInputsSnapshotOutcome.Accepted(values)
    }

    /**
     * The values the document carries, or null when it carries none it can read.
     *
     * An absent field is an EMPTY set of values, and a field that is not an object of
     * primitives is none at all: a value that cannot be read is not a value that may be
     * applied.
     */
    private fun JsonObject.values(): Map<String, String>? {
        val element = this["values"] ?: return emptyMap()
        val entries = element as? JsonObject ?: return null
        val values = LinkedHashMap<String, String>()
        for ((name, value) in entries) {
            val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
            values[name] = text
        }
        return values
    }

    /** The text [key] holds, or null when it holds none. */
    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}

/**
 * Writes the snapshot of the delivered [delivered] values at [path].
 *
 * ## What the file holds
 *
 * The schema of the document and the values that were DELIVERED. The defaults are not written:
 * the reader knows the declaration of the script, and it applies the defaults of THAT
 * declaration when it checks the values.
 *
 * ## Why it is written the way the registry writes its own
 *
 * Because a file that is created and only THEN chmod'ed has a window in which it exists with
 * the mode of the umask and with the content inside. The recipe is the one the product already
 * uses: a temporary file created with the mode it will keep, the content written into it, and
 * an ATOMIC move into place. The file is therefore never visible under any other mode.
 */
internal fun writeRunInputsSnapshot(path: Path, delivered: Map<String, String>) {
    val directory = checkNotNull(path.parent) { "the snapshot has no directory" }
    val document = runInputsDocument(delivered)
    val temporary = Files.createTempFile(directory, "${path.fileName}.", ".tmp")
    try {
        Files.setPosixFilePermissions(
            temporary,
            setOf(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            ),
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

/**
 * The document a snapshot of the parameters is written as.
 *
 * It is here so that the WRITER and the READER agree on the shape without sharing a mutable
 * thing: the writer is the service, the reader is the child, and they are two processes that
 * never meet.
 */
internal fun runInputsDocument(values: Map<String, String>): JsonObject = buildJsonObject {
    put("schema", JsonPrimitive(RunInputsReader.SCHEMA))
    put(
        "values",
        buildJsonObject {
            values.forEach { (name, value) -> put(name, JsonPrimitive(value)) }
        },
    )
}
