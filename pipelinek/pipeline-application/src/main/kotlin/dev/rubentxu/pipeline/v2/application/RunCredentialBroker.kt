package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.api.SecretStoreException
import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.service.CredentialMaterialCodec

/**
 * The broker of ONE run: it answers the credential requests of that run and of
 * no other.
 *
 * ## What it decides, and in which order
 *
 * A request is judged in this order, and the order is the contract, because each
 * step reveals less than the one after it:
 *
 * 1. **The session.** The token of the request must be the token of this run. A
 *    process that does not hold it learns nothing else.
 * 2. **The grant.** The client that started the run must have been granted the
 *    credential. A credential that is not granted is refused with the same word
 *    whether or not the store holds it, so asking cannot map the store.
 * 3. **The form.** The grant says in which form the credential may be handed
 *    over, and the request does not get a say: the run asks for the credential
 *    by name and the authorization names the form. The form is decided BEFORE
 *    anything is read.
 * 4. **The store.** Only now is the provider asked, and only for a credential
 *    that passed the three checks above.
 *
 * ## Why the provider is never reached by a request that was refused
 *
 * Because reaching it is the act of reading a secret. The broker does not read
 * a secret in order to decide whether it may hand it out.
 *
 * ## The secret in this process
 *
 * The bytes the provider returns are zeroed as soon as the answer line is built.
 * The line itself is a `String`, which the JVM cannot wipe: it lives until the
 * garbage collector takes it, and the connection it was written to is the only
 * place it was sent.
 *
 * ## Threads
 *
 * One thread accepts, and a small pool answers. A request answers on a
 * connection of its own and the connection closes after the answer, so a client
 * that is slow occupies a worker for at most the read deadline. A closed broker
 * ends the accept loop, the workers and the connections it holds.
 *
 * @param transport where the connections of the run arrive; the broker closes it.
 * @param sessionToken the token only this run holds.
 * @param grants what the client that started the run may request; copied, so a
 *   later change of the caller's set does not widen what this run may ask for.
 * @param provider the store the credentials come from, or null when there is none.
 *   The broker does NOT close it: the provider belongs to the service.
 * @param readDeadlineMillis how long a client has to send its request line.
 * @param joinMillis how long a close waits for one step to end before naming it still running.
 */
// Open so a test can fail the close of this broker without opening a socket.
internal open class RunCredentialBroker(
    transport: ServiceTransport,
    sessionToken: String,
    grants: Set<CredentialGrant>,
    private val provider: CredentialProvider?,
    readDeadlineMillis: Long = DEFAULT_READ_DEADLINE_MILLIS,
    joinMillis: Long = RunBrokerSkeleton.JOIN_MILLIS,
) : RunBrokerSkeleton(
    transport,
    sessionToken,
    "pipelinek-credential-broker-worker",
    "pipelinek-credential-broker-accept",
    readDeadlineMillis,
    joinMillis,
) {

    private val grants: Set<CredentialGrant> = grants.toSet()

    override val maxRequestLineBytes: Int = CredentialBrokerWire.MAX_REQUEST_LINE_BYTES

    /** Starts answering. Returns this broker so that the caller can hold it in one expression. */
    fun start(): RunCredentialBroker {
        startAccepting()
        return this
    }

    /**
     * The answer line for [line], whatever [line] is.
     *
     * It never throws: a request the broker cannot judge is answered with the
     * word that says so, and a failure inside the broker is answered with the
     * word that says THAT. Neither carries a message, because the failure may
     * have been made of the secret.
     */
    internal override fun answerFor(line: String): String =
        when (val reading = CredentialBrokerWire.decodeRequest(line)) {
            CredentialBrokerWire.RequestReading.Unreadable -> refused(CredentialBrokerRefusal.REQUEST_NOT_READABLE)
            is CredentialBrokerWire.RequestReading.Read -> judge(reading.request)
        }

    override fun unreadableLine(): String = refused(CredentialBrokerRefusal.REQUEST_NOT_READABLE)

    override fun failureLine(): String = refused(CredentialBrokerRefusal.BROKER_FAILED)

    private fun judge(request: CredentialBrokerWire.BrokerRequest): String {
        if (!isSessionToken(request.token)) return refused(CredentialBrokerRefusal.SESSION_NOT_RECOGNIZED)
        val granted = grants.filter { it.credentialId == request.credentialId }
        if (granted.isEmpty()) {
            return refused(CredentialBrokerRefusal.CREDENTIAL_NOT_GRANTED)
        }
        if (granted.size > 1) {
            // The operator's file refuses an id named twice, so this can only
            // happen when the grants were composed in code. Two forms of one
            // credential are two answers to one question, and the broker would
            // have to pick one of them: it refuses instead of choosing.
            return refused(CredentialBrokerRefusal.CREDENTIAL_KIND_NOT_BROKERED)
        }
        val kind = granted.single().kind
        val source = provider ?: return refused(CredentialBrokerRefusal.CREDENTIAL_NOT_AVAILABLE)
        return handOut(source, request.credentialId, kind)
    }

    /**
     * Asks the store for [credentialId] and builds the answer.
     *
     * A store that does not hold the credential, cannot read it, or holds
     * another kind of credential under that id is a store that has nothing to
     * hand out under this name; the broker says so with the words it has and
     * does not repeat what the store said.
     *
     * The FORM of the answer is the form the authorization granted, and the
     * broker checks that what it read is of that form before it encodes it: a
     * credential that is not the form the client was granted is not handed
     * over in another one.
     */
    private fun handOut(source: CredentialProvider, credentialId: String, kind: BrokeredCredentialKind): String {
        val credential = try {
            source.resolveToCredential(CredentialsId(credentialId))
        } catch (_: ConnectedCredentialDenied) {
            return refused(CredentialBrokerRefusal.CREDENTIAL_PROVIDER_DENIED)
        } catch (_: SecretStoreException) {
            return refused(CredentialBrokerRefusal.CREDENTIAL_NOT_AVAILABLE)
        } catch (_: Exception) {
            return refused(CredentialBrokerRefusal.BROKER_FAILED)
        }
        if (CredentialMaterialCodec.kindOf(credential) != kind.word) {
            return refused(CredentialBrokerRefusal.CREDENTIAL_KIND_NOT_BROKERED)
        }
        val material = CredentialMaterialCodec.encode(credential)
        try {
            if (material.size > CredentialBrokerWire.MAX_MATERIAL_BYTES) {
                return refused(CredentialBrokerRefusal.CREDENTIAL_TOO_LARGE)
            }
            return CredentialBrokerWire.encodeGranted(kind, material)
        } finally {
            material.fill(0)
            // The credential came from the provider and the broker is the one that holds it:
            // the bytes it read do not outlive the answer.
            CredentialMaterialCodec.wipe(credential)
        }
    }

    private fun refused(refusal: CredentialBrokerRefusal): String = CredentialBrokerWire.encodeRefused(refusal)

    internal companion object {

        /** How long a client has to send its request line, in milliseconds. */
        const val DEFAULT_READ_DEADLINE_MILLIS: Long = RunBrokerSkeleton.DEFAULT_READ_DEADLINE_MILLIS
    }
}
