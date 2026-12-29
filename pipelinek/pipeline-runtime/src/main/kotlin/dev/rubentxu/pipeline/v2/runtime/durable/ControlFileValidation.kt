package dev.rubentxu.pipeline.v2.runtime.durable

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Shared on-disk shape validation for the two file-based control journals.
 * Both persist the same header shape and used to validate it in two copies
 * that drifted. The refusal type stays with each adapter because
 * [divergence] is supplied by the caller, like the shared status reader.
 * An absent schema version is inherited as the supported version; a present
 * one must be that JSON number. Every refusal names the file and the reason
 * kind only; values read from the file are never echoed into a message.
 */
internal fun <T : Throwable> controlFileRootOrThrow(root: JsonElement, file: Path, divergence: (String) -> T): JsonObject =
    root as? JsonObject ?: throw divergence("control file root in $file is not a JSON object")

internal fun <T : Throwable> supportedControlSchemaVersion(element: JsonElement?, supportedVersion: Int, file: Path, divergence: (String) -> T): Int {
    element ?: return supportedVersion
    val version = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        ?: throw divergence("schemaVersion malformed in $file")
    if (version != supportedVersion) {
        throw divergence("unsupported schemaVersion in $file; supported is $supportedVersion")
    }
    return version
}

internal fun <T : Throwable> requireControlIdentity(element: JsonElement?, expected: String, file: Path, divergence: (String) -> T) {
    element ?: throw divergence("controlOpId missing in $file")
    val stored = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw divergence("controlOpId malformed in $file")
    if (stored != expected) {
        throw divergence("controlOpId mismatch in $file: stored controlOpId does not match the requested controlOpId")
    }
}

internal fun <T : Throwable> controlAttemptsOrThrow(element: JsonElement?, file: Path, divergence: (String) -> T): JsonArray {
    element ?: return JsonArray(emptyList())
    return element as? JsonArray ?: throw divergence("attempts in $file is not a JSON array")
}

internal fun <T : Throwable> controlAttemptObjectOrThrow(element: JsonElement, file: Path, divergence: (String) -> T): JsonObject =
    element as? JsonObject ?: throw divergence("attempt row in $file is not a JSON object")

internal fun <T : Throwable> controlAttemptOrdinalOrThrow(element: JsonElement?, file: Path, divergence: (String) -> T): Int {
    element ?: throw divergence("attempt missing in $file")
    val attempt = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        ?: throw divergence("attempt malformed in $file")
    if (attempt < 1) throw divergence("attempt must be >= 1 in $file")
    return attempt
}

internal fun <T : Throwable> controlBackoffMsOrThrow(element: JsonElement?, file: Path, divergence: (String) -> T): Long {
    element ?: throw divergence("currentBackoffMs missing in $file")
    val backoff = (element as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        ?: throw divergence("currentBackoffMs malformed in $file")
    if (backoff < 0) throw divergence("currentBackoffMs must be >= 0 in $file")
    return backoff
}

internal fun <T : Throwable> controlFingerprintFieldOrThrow(element: JsonElement?, file: Path, divergence: (String) -> T): String {
    element ?: return ""
    val primitive = element as? JsonPrimitive ?: throw divergence("fingerprint malformed in $file")
    if (!primitive.isString) throw divergence("fingerprint malformed in $file")
    return primitive.content
}

internal fun <T : Throwable> requireControlFingerprintHex(value: String, file: Path, divergence: (String) -> T) {
    val valid = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    if (!valid) throw divergence("fingerprint malformed in $file")
}

internal fun controlStringFieldOrNull(element: JsonElement?): String? =
    (element as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Moves [tmp] over [file], atomically where supported, plainly where not;
 * the mover seam exists only so a test can exercise the fallback branch. */
internal fun replaceControlFile(tmp: Path, file: Path,
    move: (Path, Path, Array<CopyOption>) -> Path = { s, t, o -> Files.move(s, t, *o) }) {
    try {
        move(tmp, file, arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING))
    } catch (_: AtomicMoveNotSupportedException) {
        move(tmp, file, arrayOf(StandardCopyOption.REPLACE_EXISTING))
    }
}
