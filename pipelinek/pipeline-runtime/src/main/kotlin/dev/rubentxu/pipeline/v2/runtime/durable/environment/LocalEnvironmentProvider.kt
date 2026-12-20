package dev.rubentxu.pipeline.v2.runtime.durable.environment

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.EnvironmentSpec
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentProvider
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentRefusal
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentResolution
import dev.rubentxu.pipeline.v2.domain.environment.ReusableEnvironment
import dev.rubentxu.pipeline.v2.domain.environment.checkAgainst
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.runtime.durable.credentials.CredentialBindingsPayload
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The machine configuration of reusable environments, read from system
 * properties first and environment variables second.
 *
 * Each setting has exactly one spelling in the property vocabulary and one
 * in the environment vocabulary, declared here and nowhere else. An unset
 * setting answers with its absence, never with a guessed path: a guessed
 * catalogue would resolve environments from a place nobody configured.
 */
object EnvironmentConfiguration {

    /** The system property that names the catalogue; the one spelling a launcher forwards to a child. */
    const val CATALOGUE_PROPERTY = "pipelinek.environments.catalogue"

    private const val CATALOGUE_ENVIRONMENT = "PIPELINEK_ENVIRONMENTS_CATALOGUE"

    /** The catalogue file that publishes reusable environments, if one is configured. */
    fun cataloguePath(): Path? =
        (System.getProperty(CATALOGUE_PROPERTY)?.takeIf(String::isNotBlank)
            ?: System.getenv(CATALOGUE_ENVIRONMENT)?.takeIf(String::isNotBlank))?.let(Path::of)
}

/**
 * The provider over reusable environments published in one catalogue file on
 * this machine.
 *
 * The catalogue is operator material: each entry names an environment, its
 * revision, the tools it activates, the plain variables it publishes and the
 * credential references it binds — a credential identifier and a variable,
 * never material. Resolution reads that file and verifies the reference's
 * pins against the entry it finds; it acquires nothing, so a definition that
 * is resolved but never entered has still cost nothing but a read.
 *
 * One name publishes one entry: a catalogue that published two revisions of
 * one name would make an unpinned reference ambiguous, so the duplicate is
 * refused as an invalid catalogue instead of being resolved by guesswork.
 */
class LocalEnvironmentProvider(private val cataloguePath: Path?) : EnvironmentProvider {

    override fun resolve(reference: EnvironmentReference): EnvironmentResolution {
        val path = cataloguePath
            ?: return EnvironmentResolution.Refused(
                EnvironmentRefusal.Unavailable(
                    "no reusable environment catalogue is configured; " +
                        "configure one or ask for an environment another provider publishes",
                ),
            )
        val entries = when (val load = EnvironmentCatalogueFile.load(path)) {
            is EnvironmentCatalogueLoad.Loaded -> load.definitions
            is EnvironmentCatalogueLoad.Failed -> return EnvironmentResolution.Refused(
                EnvironmentRefusal.InvalidDefinition(load.detail),
            )
        }
        val found = entries.firstOrNull { it.definition.name == reference.name }
            ?: return EnvironmentResolution.Refused(EnvironmentRefusal.NotFound(reference))
        val definition = found.definition
        val declaredLock = found.lock
        if (declaredLock != null && declaredLock != definition.lockDigest()) {
            return EnvironmentResolution.Refused(
                EnvironmentRefusal.InvalidDefinition(
                    "the catalogue entry for '${definition.name}' declares lock " +
                        "'${declaredLock.value}' but its content locks to " +
                        "'${definition.lockDigest().value}'",
                ),
            )
        }
        val refusal = reference.checkAgainst(definition)
        return if (refusal == null) {
            EnvironmentResolution.Resolved(definition)
        } else {
            EnvironmentResolution.Refused(refusal)
        }
    }

    companion object {

        /** The provider over the catalogue this machine configuration names, if any. */
        fun fromEnvironment(): LocalEnvironmentProvider =
            LocalEnvironmentProvider(EnvironmentConfiguration.cataloguePath())
    }
}

/**
 * The provider a run uses when its caller names none: the catalogue of this
 * machine, or a refusal that says none is configured. It never answers from
 * a guessed source.
 */
internal fun configuredEnvironmentProvider(): EnvironmentProvider =
    LocalEnvironmentProvider.fromEnvironment()

/** The outcome of reading the environment catalogue as written. */
internal sealed interface EnvironmentCatalogueLoad {

    /** The catalogue read cleanly; every entry is a definition. */
    data class Loaded(val definitions: List<EnvironmentCatalogueEntry>) : EnvironmentCatalogueLoad

    /** The catalogue could not be read as written; the detail names the field. */
    data class Failed(val detail: String) : EnvironmentCatalogueLoad
}

/** One catalogue entry: the definition it publishes and the lock it declares, if any. */
internal data class EnvironmentCatalogueEntry(
    val definition: ReusableEnvironment,
    val lock: Digest?,
)

/**
 * The file form of the environment catalogue.
 *
 * The file is read element by element into domain types, whose own guards
 * reject what the catalogue promises: a malformed file answers as a failed
 * load naming the field, never as a catalogue nobody approved. Credential
 * bindings are decoded by the one bindings codec the credential scope
 * already uses, so a catalogue entry and a `withCredentials` payload cannot
 * disagree about what a binding is.
 */
internal object EnvironmentCatalogueFile {

    /** Loads the catalogue at [path], answering the named reason when it cannot be read as written. */
    fun load(path: Path): EnvironmentCatalogueLoad {
        if (!Files.isRegularFile(path)) {
            return EnvironmentCatalogueLoad.Failed("catalogue '$path' is not a file")
        }
        val root = try {
            Json.parseToJsonElement(Files.readString(path)).jsonObject
        } catch (error: Exception) {
            return EnvironmentCatalogueLoad.Failed("catalogue '$path' is not a JSON object: ${error.message}")
        }
        return try {
            val entries = (root["environments"]?.jsonArray ?: error("catalogue requires an 'environments' array"))
                .map { element -> entry(element.jsonObject) }
            val duplicate = entries.groupBy { it.definition.name }.entries.firstOrNull { it.value.size > 1 }
            if (duplicate != null) {
                return EnvironmentCatalogueLoad.Failed(
                    "catalogue publishes environment '${duplicate.key}' more than once",
                )
            }
            EnvironmentCatalogueLoad.Loaded(entries)
        } catch (error: IllegalArgumentException) {
            EnvironmentCatalogueLoad.Failed(error.message ?: "catalogue is invalid")
        } catch (error: IllegalStateException) {
            EnvironmentCatalogueLoad.Failed(error.message ?: "catalogue is invalid")
        }
    }

    private fun entry(obj: JsonObject): EnvironmentCatalogueEntry {
        val name = obj.requiredText("name")
        val tools = (obj["tools"]?.jsonArray.orEmpty()).map { element ->
            val tool = element.jsonObject
            ToolRequirement(
                name = tool.requiredText("name"),
                version = tool.requiredText("version"),
                digest = tool["digest"]?.jsonPrimitive?.contentOrNull?.let { Digest(it) },
            )
        }
        val variables = (obj["variables"] as? JsonObject)?.mapValues { (_, value) ->
            value.jsonPrimitive.contentOrNull ?: error("variable values must be text")
        }.orEmpty()
        val credentials = obj["credentials"]?.let { credentialsElement ->
            val wrapped = buildJsonObject { put("bindings", credentialsElement) }
            CredentialBindingsPayload.decode(wrapped.toString())
        }.orEmpty()
        val definition = ReusableEnvironment(
            name = name,
            revision = obj.requiredText("revision"),
            tools = tools,
            variables = EnvironmentSpec(variables),
            credentials = credentials,
        )
        return EnvironmentCatalogueEntry(
            definition = definition,
            lock = obj["lock"]?.jsonPrimitive?.contentOrNull?.let { Digest(it) },
        )
    }

    private fun JsonObject.requiredText(field: String): String =
        this[field]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: error("catalogue entry requires a non-blank '$field'")
}
