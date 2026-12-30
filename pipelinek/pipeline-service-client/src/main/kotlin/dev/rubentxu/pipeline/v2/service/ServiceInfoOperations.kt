package dev.rubentxu.pipeline.v2.service

/**
 * The operations that describe the service itself: its version and its health.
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

}
