package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The broker of ONE run, with the directory where the run finds it.
 *
 * ## What the directory holds
 *
 * Two files and nothing else: the socket of the broker and the token of the
 * session. The directory is created private and empty by this very call, so the
 * socket is never born where others can walk and the token never exists under
 * another mode. The run learns the directory from its arguments, reads the token
 * once and deletes the file; it holds no secret of any credential.
 *
 * ## Whose lifetime it is
 *
 * The lease is opened BEFORE the child is launched and closed when the run is
 * over, whatever way it ended. Closing stops the broker, removes the socket and
 * removes the directory; a lease that was closed answers nobody, so a token that
 * a process kept after the run ended opens nothing. [close] is idempotent
 * because a run can end through more than one path.
 *
 * ## Why the name of the directory is random and short
 *
 * A Unix socket path cannot be longer than the runtime binds, and a name made of
 * the identity of the run would make the limit depend on it. The name says
 * nothing about the run; the service knows which lease belongs to which run.
 *
 * ## A provider that belongs to the run
 *
 * A lease may own the provider its broker reads from. A provider the lease owns is closed with
 * it, also when the lease could not be opened, so the service never has to remember to give it
 * back; a provider the lease does not own is the service's, shared by every broker, and the
 * lease never closes it.
 *
 * A lease may also serve the tool broker of the run, on its own socket with its own token, when
 * the run was started naming a tool provider. The two brokers are independent: a lease that
 * serves tools serves credentials only when [servesCredentials] says so, and a run given tools
 * from a controller and no credential broker keeps opening the local store for its credentials
 * exactly as a run without a broker does.
 *
 * @property directory where the run finds the socket and the token.
 * @property servesCredentials whether this lease opened the credential broker of the run.
 * @property servesTools whether this lease opened the tool broker of the run.
 */
internal open class RunBrokerLease internal constructor(
    val directory: Path,
    private val broker: RunCredentialBroker?,
    private val toolBroker: RunToolBroker?,
    private val owned: CredentialProvider?,
    private val ownedToolPort: ToolBrokerPort?,
    val servesCredentials: Boolean,
    val servesTools: Boolean,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    /**
     * Stops the brokers, removes everything the lease created and closes what the lease owns.
     * Idempotent.
     *
     * The brokers go first: stopping them interrupts a request that is waiting for a connected
     * controller, and only then is a provider closed, so that whatever it still holds for the
     * run is released after nothing can ask for more.
     */
    open override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            broker?.close()
        } finally {
            try {
                toolBroker?.close()
            } finally {
                try {
                    deleteTree(directory)
                } finally {
                    closeQuietly(owned)
                    closeToolPort(ownedToolPort)
                }
            }
        }
    }

    internal companion object {

        /** The name of the socket inside the directory of a lease. */
        const val SOCKET_FILE_NAME: String = "broker.sock"

        /** The name of the file with the token of the session. */
        const val TOKEN_FILE_NAME: String = "session"

        /** The name of the tool socket inside the directory of a lease. */
        const val TOOL_SOCKET_FILE_NAME: String = "tool.sock"

        /** The name of the file with the token of the tool session. */
        const val TOOL_TOKEN_FILE_NAME: String = "tool-session"

        /**
         * The longest socket path the runtime binds, in UTF-8 bytes.
         *
         * The kernel keeps 107 bytes of `sun_path` below its terminator, but the
         * JDK refuses a path of 107 bytes already, so the budget is the stricter
         * of the two: a path above it is a lease that could never be started.
         */
        const val MAX_SOCKET_PATH_BYTES: Int = 106

        private const val DIRECTORY_NAME_CHARS: Int = 12

        private val PRIVATE_DIRECTORY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

        private val PRIVATE_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

        /**
         * Whether a lease below [root] gets a socket path the runtime binds.
         *
         * The service asks it when it starts, so that a root that is too deep is
         * a refusal to start and not a refusal of every run.
         */
        fun fitsBelow(root: Path): Boolean =
            socketPathBytes(root.toAbsolutePath().resolve("x".repeat(DIRECTORY_NAME_CHARS))) <= MAX_SOCKET_PATH_BYTES

        /**
         * Opens the broker of one run below [root].
         *
         * The order is the contract: the length of the path is judged before
         * anything exists, then the directory is created private, then the token
         * is written with the mode it keeps, and only then does the socket
         * appear and the broker start answering. A failure at any step removes
         * what the earlier steps created.
         *
         * @param grants what the run may ask for; an empty set is a run that is
         *   refused everything it asks.
         * @param provider where the credentials come from, or null when there is
         *   no store behind the service.
         * @param ownsProvider whether the lease owns [provider]: it closes it with the lease,
         *   and closes it too when the lease cannot be opened.
         * @param toolPort where the tool releases of the run come from, or null when this lease
         *   serves no tool broker.
         * @param serveCredentials whether this lease opens the credential broker. False is a
         *   lease for tools alone: the run is given no credential broker and keeps the
         *   credential seam it would have had without one.
         * @param ownsToolPort whether the lease owns [toolPort], closed with the lease and also
         *   when the lease cannot be opened.
         * @throws RunBrokerLeaseException when the lease could not be opened.
         */
        fun open(
            root: Path,
            grants: Set<CredentialGrant>,
            provider: CredentialProvider?,
            ownsProvider: Boolean = false,
            toolPort: ToolBrokerPort? = null,
            serveCredentials: Boolean = true,
            ownsToolPort: Boolean = false,
        ): RunBrokerLease {
            val owned = provider.takeIf { ownsProvider }
            val ownedToolPort = toolPort.takeIf { ownsToolPort }
            try {
                return bind(root, grants, provider, owned, toolPort, ownedToolPort, serveCredentials)
            } catch (failure: RunBrokerLeaseException) {
                closeQuietly(owned)
                closeToolPort(ownedToolPort)
                throw failure
            }
        }

        private fun bind(
            root: Path,
            grants: Set<CredentialGrant>,
            provider: CredentialProvider?,
            owned: CredentialProvider?,
            toolPort: ToolBrokerPort?,
            ownedToolPort: ToolBrokerPort?,
            serveCredentials: Boolean,
        ): RunBrokerLease {
            val absoluteRoot = root.toAbsolutePath()
            val name = UUID.randomUUID().toString().replace("-", "").take(DIRECTORY_NAME_CHARS)
            val directory = absoluteRoot.resolve(name)
            if (socketPathBytes(directory) > MAX_SOCKET_PATH_BYTES) {
                throw RunBrokerLeaseException("the socket path of a run broker is longer than a socket can be bound to")
            }
            try {
                Files.createDirectories(absoluteRoot, PRIVATE_DIRECTORY)
                Files.createDirectory(directory, PRIVATE_DIRECTORY)
            } catch (_: IOException) {
                throw RunBrokerLeaseException("the directory of a run broker could not be created")
            }
            val transports = mutableListOf<UnixSocketTransport>()
            try {
                val broker = if (serveCredentials) {
                    val token = CredentialBrokerWire.newSessionToken()
                    writeToken(directory.resolve(TOKEN_FILE_NAME), token)
                    val transport = UnixSocketTransport.bind(directory.resolve(SOCKET_FILE_NAME))
                    transports.add(transport)
                    RunCredentialBroker(transport, token, grants, provider).start()
                } else {
                    null
                }
                val toolBroker = if (toolPort != null) {
                    val toolToken = CredentialBrokerWire.newSessionToken()
                    writeToken(directory.resolve(TOOL_TOKEN_FILE_NAME), toolToken)
                    val toolTransport = UnixSocketTransport.bind(directory.resolve(TOOL_SOCKET_FILE_NAME))
                    transports.add(toolTransport)
                    RunToolBroker(toolTransport, toolToken, toolPort).start()
                } else {
                    null
                }
                return RunBrokerLease(
                    directory = directory,
                    broker = broker,
                    toolBroker = toolBroker,
                    owned = owned,
                    ownedToolPort = ownedToolPort,
                    servesCredentials = serveCredentials,
                    servesTools = toolPort != null,
                )
            } catch (_: Exception) {
                try {
                    transports.forEach { transport ->
                        try {
                            transport.close()
                        } catch (_: Exception) {
                            // Every transport is closed on the way out; one that resists does not stop the rest.
                        }
                    }
                } finally {
                    deleteTree(directory)
                }
                throw RunBrokerLeaseException("the broker of a run could not be started")
            }
        }

        /**
         * Removes what earlier processes of the service left below [root].
         *
         * It is called once, after the service owns its own socket: from then on
         * no other service of this machine can be using the directory, and the
         * runs that a previous process supervised have lost their broker with it.
         */
        fun sweep(root: Path) {
            val absolute = root.toAbsolutePath()
            if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) return
            try {
                Files.newDirectoryStream(absolute).use { entries ->
                    entries.forEach { deleteTree(it) }
                }
            } catch (_: IOException) {
                // A leftover that cannot be listed is a leftover that stays; the next start tries again.
            }
        }

        /** Closes [provider] if there is one; a failure to give it back must not hide how the lease ended. */
        private fun closeQuietly(provider: CredentialProvider?) {
            try {
                provider?.close()
            } catch (_: Exception) {
                // The lease is going away; there is nobody to tell and nothing left to protect.
            }
        }

        /** Closes [port] if there is one; a failure to give it back must not hide how the lease ended. */
        private fun closeToolPort(port: ToolBrokerPort?) {
            try {
                port?.close()
            } catch (_: Exception) {
                // The lease is going away; there is nobody to tell and nothing left to protect.
            }
        }

        private fun socketPathBytes(directory: Path): Int =
            directory.resolve(SOCKET_FILE_NAME).toString().toByteArray(Charsets.UTF_8).size

        private fun writeToken(file: Path, token: String) {
            val bytes = token.toByteArray(Charsets.UTF_8)
            try {
                Files.newByteChannel(
                    file,
                    setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PRIVATE_FILE,
                ).use { channel -> channel.write(ByteBuffer.wrap(bytes)) }
            } finally {
                bytes.fill(0)
            }
        }

        /** Deletes [entry] and, when it is a directory, what it holds. A link is deleted and not followed. */
        private fun deleteTree(entry: Path) {
            try {
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    Files.newDirectoryStream(entry).use { children ->
                        children.forEach { deleteTree(it) }
                    }
                }
                Files.deleteIfExists(entry)
            } catch (_: IOException) {
                // What cannot be deleted stays for the next sweep; failing here would hide the failure that came first.
            }
        }
    }
}

/**
 * The broker of a run could not be opened.
 *
 * The message is fixed: it reaches the answer of the service, and nothing in it
 * was read from the machine.
 */
internal class RunBrokerLeaseException(message: String) : RuntimeException(message)

/**
 * Where the runs of one service open their brokers.
 *
 * The service holds one factory when it was started with credential grants. The
 * [provider] is the service's own access to the local store, shared by every
 * broker and owned by whoever composed the service; a broker never closes it.
 *
 * ## Whose grants a broker gets
 *
 * The ones of the client that started the run, looked up by the digest of that
 * client's token and frozen when the lease opens. A client the service does not
 * know, or none, gets an empty set: its run has a broker that refuses
 * everything, and not a run with the broker of somebody else.
 *
 * @param root the directory below which every lease gets its own directory.
 * @param provider the local provider the brokers read from, or null when there is no store.
 * @param grantsOf the grants of the authorization whose token has the given digest.
 */
internal class RunBrokerFactory(
    private val root: Path,
    private val provider: CredentialProvider?,
    private val grantsOf: (String?) -> Set<CredentialGrant>,
) {

    /** The grants of the client whose token has [clientDigest]. */
    fun grantsFor(clientDigest: String?): Set<CredentialGrant> = grantsOf(clientDigest)

    /** The service's own credential provider, shared by every broker it opens. */
    fun localProvider(): CredentialProvider? = provider

    /** The broker of one run started by the client whose token has [clientDigest]. */
    fun open(clientDigest: String?): RunBrokerLease =
        openForRun(clientDigest, provider, ownsCredential = false, toolPort = null, serveCredentials = true)

    /**
     * The broker of one run whose credentials are held by a connected controller.
     *
     * The grants are the same ones [open] gives that client; what changes is where the bytes come
     * from. [connected] belongs to the run: the lease closes it when the run is over, and also
     * when the lease cannot be opened. The service's own provider is not consulted, so a
     * credential the controller refuses is never looked up anywhere else.
     *
     * The grants are handed to [buildConnected] rather than only to the lease: a provider that
     * asks a controller for a credential has to ask for it in the FORM the authorization granted,
     * and the grants are where that form is written down. Computing them once and giving them to
     * both is what keeps the two from disagreeing.
     */
    fun openConnected(
        clientDigest: String?,
        buildConnected: (Set<CredentialGrant>) -> CredentialProvider,
    ): RunBrokerLease {
        val grants = grantsOf(clientDigest)
        return RunBrokerLease.open(root, grants, buildConnected(grants), ownsProvider = true)
    }

    /**
     * The broker of one run, with the credential provider and the tool port the run was given.
     *
     * The grants are the ones of the client that started the run, looked up once here. A
     * [toolPort] belongs to the run: the lease closes it when the run is over, and also when
     * the lease cannot be opened. With [serveCredentials] false the lease opens no credential
     * broker at all, and the run keeps the credential seam it would have had without a lease:
     * tools from a controller and credentials from the local store are not mixed by accident.
     */
    fun openForRun(
        clientDigest: String?,
        credentialProvider: CredentialProvider?,
        ownsCredential: Boolean,
        toolPort: ToolBrokerPort?,
        serveCredentials: Boolean,
    ): RunBrokerLease =
        RunBrokerLease.open(
            root = root,
            grants = grantsOf(clientDigest),
            provider = credentialProvider,
            ownsProvider = ownsCredential,
            toolPort = toolPort,
            serveCredentials = serveCredentials,
            ownsToolPort = toolPort != null,
        )

    /** Removes the leftovers of earlier processes of the service. */
    fun sweep() = RunBrokerLease.sweep(root)

    /** Whether the socket path of a lease fits what the runtime binds. */
    fun fits(): Boolean = RunBrokerLease.fitsBelow(root)
}
