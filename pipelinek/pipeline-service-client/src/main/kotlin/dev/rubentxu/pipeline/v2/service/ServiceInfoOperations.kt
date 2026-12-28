package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The operations that describe the service itself: its version, its health and the parameters a
 * script declares.
 *
 * These are the implementation behind the facade of [ServiceClient]: the client keeps the public
 * signatures and their documentation, and the reading of each answer lives here, narrowed exactly
 * as a member would narrow it — a refusal stays a refusal, and an answer in a shape nobody asked
 * for is [ServiceAnswer.Unreadable].
 */
internal object ServiceInfoOperations {

    /** The version of the service and of the protocol. */
    fun version(client: ServiceClient): ServiceAnswer<ServiceVersion> =
        client.narrowAnswer(client.ask(ServiceRequest.Version(client.schema))) { result ->
            val version = result.string("productVersion")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no productVersion")
            ServiceAnswer.Answered(ServiceVersion(result.string("schema") ?: client.schema, version))
        }

    /** The health of the service. */
    fun health(client: ServiceClient): ServiceAnswer<ServiceHealth> =
        client.narrowAnswer(client.ask(ServiceRequest.Health(client.schema))) { result ->
            val eventStore = result.string("eventStore")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no eventStore")
            val controlRoot = result.string("controlRoot")
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no controlRoot")
            ServiceAnswer.Answered(
                ServiceHealth(
                    schema = result.string("schema") ?: client.schema,
                    productVersion = result.string("productVersion") ?: "unknown",
                    eventStore = eventStore,
                    eventStorePresent = result.boolean("eventStorePresent") ?: false,
                    controlRoot = controlRoot,
                    controlRootPresent = result.boolean("controlRootPresent") ?: false,
                ),
            )
        }

    /** The description of the parameters of [script], as [ServiceClient.describeParameters] documents it. */
    fun describeParameters(client: ServiceClient, script: String): ServiceAnswer<ServiceParameterDescription> =
        client.narrowAnswer(client.ask(ServiceRequest.DescribeParameters(client.schema, script))) { result ->
            val description = result["description"] as? JsonObject
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no description")
            val contract = result["contract"]?.let { ParameterContractCodec.decodeParameterContract(it) }
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no contract")
            val contractSha256 = (result["contractSha256"] as? JsonPrimitive)?.contentOrNull
                ?: return@narrowAnswer ServiceAnswer.Unreadable("no contract digest")
            if (contractSha256 != ServiceCodec.parameterContractDigest(contract)) {
                return@narrowAnswer ServiceAnswer.Unreadable(
                    "the contract the answer carries is not the one its digest names",
                )
            }
            ServiceAnswer.Answered(ServiceParameterDescription(client.schema, description, contract, contractSha256))
        }
}
