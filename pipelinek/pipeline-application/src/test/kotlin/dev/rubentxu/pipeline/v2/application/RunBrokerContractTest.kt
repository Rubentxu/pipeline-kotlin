package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.credentials.api.SecretStoreTamperException
import dev.rubentxu.pipeline.v2.credentials.spi.CredentialProvider
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.SecretHandle
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.SecretText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The cycle both brokers of a run share, tried against each of them.
 *
 * ## The guarantee under trial
 *
 * That a transport failure, a client that closes or goes quiet, a line too big to read, a
 * connection that fails while it is read and a request still held when the broker closes are
 * the same facts for the credential broker and for the tool broker: answered nothing or with
 * the broker's own fixed word, the connection closed, the close bounded by the join even
 * when a worker does not hear the interruption, and every step of that close that did not land
 * told apart by phase and kind instead of staying silent.
 *
 * ## Why this instrument
 *
 * The two brokers differ in what a request means and in the words they answer with; everything
 * around that judgement — accepting, reading one line, closing — is one cycle. Trying the cycle
 * through doubles of the transport and of each broker's own door (the store, the port) shows
 * the sameness without a socket: the rows that need a real socket are in the integration lane.
 *
 * ## What this does not freeze
 *
 * The words themselves, which each broker's own rows pin, and the production length of the
 * closing join, which stays the protective maximum per closing step: the rows about waiting
 * drive the wait decision with a controlled wait instead of paying it, and one row keeps
 * real threads under a short protective join.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RunBrokerContractTest {

    @Test
    fun `both brokers answer nothing to a client that closes or goes quiet and close the connection`() {
        val credentialTransport = QueueTransport()
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = releasedLatch()),
            transport = credentialTransport,
        ).start()
        val toolTransport = QueueTransport()
        val toolBroker = toolBroker(toolTransport, CountingToolPort()).start()
        try {
            val closedCredential = ConnectionDouble(ServiceRead.Closed)
            val quietCredential = ConnectionDouble(ServiceRead.TimedOut)
            credentialTransport.offer(closedCredential)
            credentialTransport.offer(quietCredential)
            closedCredential.awaitClosed()
            quietCredential.awaitClosed()

            val closedTool = ConnectionDouble(ServiceRead.Closed)
            val quietTool = ConnectionDouble(ServiceRead.TimedOut)
            toolTransport.offer(closedTool)
            toolTransport.offer(quietTool)
            closedTool.awaitClosed()
            quietTool.awaitClosed()

            assertTrue(
                closedCredential.written.isEmpty() && quietCredential.written.isEmpty() &&
                    closedTool.written.isEmpty() && quietTool.written.isEmpty(),
                "nobody is there to hear an answer, on either broker",
            )
        } finally {
            credentialBroker.close()
            toolBroker.close()
        }
    }

    @Test
    fun `both brokers refuse a line too big as unreadable in their own word and close the connection`() {
        val credentialTransport = QueueTransport()
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = releasedLatch()),
            transport = credentialTransport,
        ).start()
        val toolTransport = QueueTransport()
        val toolBroker = toolBroker(toolTransport, CountingToolPort()).start()
        try {
            val credentialConnection = ConnectionDouble(ServiceRead.TooLarge)
            credentialTransport.offer(credentialConnection)
            credentialConnection.awaitClosed()
            val credentialRefusal = assertInstanceOf(
                CredentialBrokerWire.ResponseReading.Refused::class.java,
                CredentialBrokerWire.decodeResponse(credentialConnection.written.single()),
            )
            assertEquals(CredentialBrokerRefusal.REQUEST_NOT_READABLE, credentialRefusal.refusal)

            val toolConnection = ConnectionDouble(ServiceRead.TooLarge)
            toolTransport.offer(toolConnection)
            toolConnection.awaitClosed()
            val toolRefusal = assertInstanceOf(
                ToolBrokerWire.ResponseReading.Refused::class.java,
                ToolBrokerWire.decodeResponse(toolConnection.written.single()),
            )
            assertEquals(ToolBrokerWire.REFUSAL_REQUEST_NOT_READABLE, toolRefusal.word)
        } finally {
            credentialBroker.close()
            toolBroker.close()
        }
    }

    @Test
    fun `both brokers tell a connection whose read fails that the broker failed and say nothing of why`() {
        val credentialTransport = QueueTransport()
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = releasedLatch()),
            transport = credentialTransport,
        ).start()
        val toolTransport = QueueTransport()
        val toolBroker = toolBroker(toolTransport, CountingToolPort()).start()
        try {
            val credentialConnection = ConnectionDouble(ServiceRead.Closed, failReads = true)
            credentialTransport.offer(credentialConnection)
            credentialConnection.awaitClosed()
            val credentialLine = credentialConnection.written.single()
            val credentialRefusal = assertInstanceOf(
                CredentialBrokerWire.ResponseReading.Refused::class.java,
                CredentialBrokerWire.decodeResponse(credentialLine),
            )
            assertEquals(CredentialBrokerRefusal.BROKER_FAILED, credentialRefusal.refusal)
            assertFalse(credentialLine.contains(SECRET_WORD), "the failure may be made of a secret: $credentialLine")

            val toolConnection = ConnectionDouble(ServiceRead.Closed, failReads = true)
            toolTransport.offer(toolConnection)
            toolConnection.awaitClosed()
            val toolLine = toolConnection.written.single()
            val toolRefusal = assertInstanceOf(
                ToolBrokerWire.ResponseReading.Refused::class.java,
                ToolBrokerWire.decodeResponse(toolLine),
            )
            assertEquals(ToolBrokerWire.REFUSAL_BROKER_FAILED, toolRefusal.word)
            assertFalse(toolLine.contains(SECRET_WORD), "the failure may be made of a secret: $toolLine")
        } finally {
            credentialBroker.close()
            toolBroker.close()
        }
    }

    @Test
    fun `both brokers end when the transport fails and still close cleanly`() {
        val credentialTransport = FailingTransport()
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = releasedLatch()),
            transport = credentialTransport,
        ).start()
        val toolTransport = FailingTransport()
        val toolBroker = toolBroker(toolTransport, CountingToolPort()).start()
        try {
            assertTrue(
                awaitBrokerThreadsGone("pipelinek-credential-broker-accept"),
                "a transport that cannot accept ends the accept loop instead of spinning",
            )
            assertTrue(awaitBrokerThreadsGone("pipelinek-tool-broker-accept"))
        } finally {
            credentialBroker.close()
            credentialBroker.close()
            toolBroker.close()
            toolBroker.close()
        }
        assertTrue(credentialTransport.closed.get() >= 1, "the credential broker releases its transport")
        assertTrue(toolTransport.closed.get() >= 1, "the tool broker releases its transport")
    }

    @Test
    fun `both brokers tell apart a transport that fails to close by step and kind, saying nothing of the failure`() {
        val credentialFailure = IOException("token=$SECRET_WORD at /private/path")
        val credentialTransport = FailingCloseTransport(credentialFailure)
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = releasedLatch()),
            transport = credentialTransport,
        ).start()
        val toolFailure = IOException("tool token=$SECRET_WORD at /private/path")
        val toolTransport = FailingCloseTransport(toolFailure)
        val toolBroker = toolBroker(toolTransport, CountingToolPort()).start()

        val credentialThrown = assertThrows(BrokerCloseException::class.java) { credentialBroker.close() }
        val toolThrown = assertThrows(BrokerCloseException::class.java) { toolBroker.close() }

        assertEquals(
            listOf(RunBrokerSkeleton.STEP_TRANSPORT), credentialThrown.failures.map { it.step },
            "the credential broker names the step that failed",
        )
        assertEquals(
            listOf(RunBrokerSkeleton.STEP_TRANSPORT), toolThrown.failures.map { it.step },
            "and the tool broker names the same step",
        )
        assertEquals(listOf("IOException", "IOException"), listOf(credentialThrown.failures.single().kind, toolThrown.failures.single().kind))
        assertFalse(credentialThrown.acceptorStillRunning || credentialThrown.workersStillRunning, "no thread is left behind either close")
        assertFalse(toolThrown.acceptorStillRunning || toolThrown.workersStillRunning)
        assertFalse(
            credentialThrown.message!!.contains(SECRET_WORD) || credentialThrown.message!!.contains("/private/path") ||
                toolThrown.message!!.contains(SECRET_WORD) || toolThrown.message!!.contains("/private/path"),
            "the message of a closing that did not land carries nothing the failure carried",
        )
        assertEquals(1, credentialTransport.closed.get(), "the credential transport was released once")
        assertEquals(1, toolTransport.closed.get(), "and so was the tool transport")
        credentialBroker.close()
        toolBroker.close()
    }

    @Test
    fun `closing either broker is bounded and told apart while a request is still held past the interruption`() {
        val credentialRelease = CountDownLatch(1)
        val credentialEntered = CountDownLatch(1)
        val credentialTransport = QueueTransport()
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = credentialRelease, entered = credentialEntered),
            transport = credentialTransport,
            joinMillis = CONTROLLED_JOIN_MILLIS,
        ).start()

        val toolRelease = CountDownLatch(1)
        val toolEntered = CountDownLatch(1)
        val toolTransport = QueueTransport()
        val toolBroker = toolBroker(
            toolTransport,
            CountingToolPort(release = toolRelease, entered = toolEntered),
            joinMillis = CONTROLLED_JOIN_MILLIS,
        ).start()
        try {
            val credentialConnection = ConnectionDouble(
                ServiceRead.Line(CredentialBrokerWire.encodeRequest(TOKEN, "deploy-key")),
            )
            credentialTransport.offer(credentialConnection)
            assertTrue(credentialEntered.await(10, TimeUnit.SECONDS), "the credential worker picked the request up")

            val toolConnection = ConnectionDouble(
                ServiceRead.Line(ToolBrokerWire.encodeRelease(TOKEN, "key-1")),
            )
            toolTransport.offer(toolConnection)
            assertTrue(toolEntered.await(10, TimeUnit.SECONDS), "the tool worker picked the request up")

            val credentialStarted = System.nanoTime()
            val credentialThrown = assertThrows(BrokerCloseException::class.java) { credentialBroker.close() }
            val credentialElapsed = (System.nanoTime() - credentialStarted) / 1_000_000L
            val toolStarted = System.nanoTime()
            val toolThrown = assertThrows(BrokerCloseException::class.java) { toolBroker.close() }
            val toolElapsed = (System.nanoTime() - toolStarted) / 1_000_000L

            assertTrue(
                credentialElapsed in 50L..10_000L,
                "the credential close waited out its controlled join and no longer: ${credentialElapsed}ms",
            )
            assertTrue(
                toolElapsed in 50L..10_000L,
                "the tool close waited out its controlled join and no longer: ${toolElapsed}ms",
            )
            assertEquals(
                listOf(RunBrokerSkeleton.STEP_WORKERS), credentialThrown.failures.map { it.step },
                "the credential workers are the step that did not land",
            )
            assertEquals(
                listOf(RunBrokerSkeleton.STEP_WORKERS), toolThrown.failures.map { it.step },
                "and the tool workers are the same step",
            )
            assertEquals(listOf("TimeoutException"), credentialThrown.failures.map { it.kind })
            assertEquals(listOf("TimeoutException"), toolThrown.failures.map { it.kind })
            assertTrue(credentialThrown.workersStillRunning, "the held credential worker is named as still running")
            assertTrue(toolThrown.workersStillRunning, "and so is the held tool worker")
            assertFalse(credentialThrown.acceptorStillRunning || toolThrown.acceptorStillRunning, "no acceptor is left behind")
        } finally {
            credentialRelease.countDown()
            toolRelease.countDown()
            credentialBroker.close()
            toolBroker.close()
        }
    }

    @Test
    fun `an interrupted close of either broker attempts every step, names the interruption and restores the interrupt`() {
        val credentialRelease = CountDownLatch(1)
        val credentialEntered = CountDownLatch(1)
        val credentialTransport = QueueTransport()
        val credentialBroker = credentialBroker(
            QueueTransportProvider(release = credentialRelease, entered = credentialEntered),
            transport = credentialTransport,
            joinMillis = CONTROLLED_JOIN_MILLIS,
        ).start()

        val toolRelease = CountDownLatch(1)
        val toolEntered = CountDownLatch(1)
        val toolTransport = QueueTransport()
        val toolBroker = toolBroker(
            toolTransport,
            CountingToolPort(release = toolRelease, entered = toolEntered),
            joinMillis = CONTROLLED_JOIN_MILLIS,
        ).start()
        try {
            credentialTransport.offer(
                ConnectionDouble(ServiceRead.Line(CredentialBrokerWire.encodeRequest(TOKEN, "deploy-key"))),
            )
            assertTrue(credentialEntered.await(10, TimeUnit.SECONDS), "the credential worker picked the request up")
            toolTransport.offer(ConnectionDouble(ServiceRead.Line(ToolBrokerWire.encodeRelease(TOKEN, "key-1"))))
            assertTrue(toolEntered.await(10, TimeUnit.SECONDS), "the tool worker picked the request up")

            Thread.currentThread().interrupt()
            val credentialThrown = assertThrows(BrokerCloseException::class.java) { credentialBroker.close() }
            assertTrue(Thread.currentThread().isInterrupted, "the credential close restores the interrupt it met")
            val toolThrown = assertThrows(BrokerCloseException::class.java) { toolBroker.close() }
            assertTrue(Thread.currentThread().isInterrupted, "and so does the tool close")

            assertTrue(
                credentialThrown.failures.any { it.kind == "InterruptedException" },
                "the credential interruption is its own failure: ${credentialThrown.failures.map { it.step to it.kind }}",
            )
            assertTrue(
                toolThrown.failures.any { it.kind == "InterruptedException" },
                "and the tool interruption is its own failure: ${toolThrown.failures.map { it.step to it.kind }}",
            )
            assertTrue(credentialThrown.workersStillRunning, "the impatient close names the credential workers it left")
            assertTrue(toolThrown.workersStillRunning, "and the tool workers it left")
            assertEquals(1, credentialTransport.closed.get(), "the credential transport was still released")
            assertEquals(1, toolTransport.closed.get(), "and so was the tool transport")
        } finally {
            Thread.interrupted()
            credentialRelease.countDown()
            toolRelease.countDown()
        }
    }

    @Test
    fun `the closing wait decision tells a normal end, an expiry and an interruption apart without waiting`() {
        assertEquals(BrokerJoinOutcome.Ended, brokerJoinOutcome { true }, "a step that ended is a normal end")
        assertEquals(BrokerJoinOutcome.Expired, brokerJoinOutcome { false }, "a wait that ran out is an expiry")
        val interruption = InterruptedException("held by the test")
        assertEquals(
            BrokerJoinOutcome.Interrupted(interruption),
            brokerJoinOutcome { throw interruption },
            "an interruption while waiting is its own outcome, carrying the interruption",
        )
        assertEquals(
            2_000L,
            RunBrokerSkeleton.JOIN_MILLIS,
            "production keeps its protective maximum per closing step",
        )
    }

    private fun credentialBroker(
        provider: CredentialProvider,
        transport: ServiceTransport = QueueTransport(),
        joinMillis: Long = RunBrokerSkeleton.JOIN_MILLIS,
    ): RunCredentialBroker = RunCredentialBroker(
        transport = transport,
        sessionToken = TOKEN,
        grants = setOf(CredentialGrant("deploy-key", BrokeredCredentialKind.STRING)),
        provider = provider,
        readDeadlineMillis = 1_000L,
        joinMillis = joinMillis,
    )

    private fun toolBroker(
        transport: ServiceTransport,
        port: ToolBrokerPort,
        joinMillis: Long = RunBrokerSkeleton.JOIN_MILLIS,
    ): RunToolBroker = RunToolBroker(
        transport = transport,
        sessionToken = TOKEN,
        port = port,
        readDeadlineMillis = 1_000L,
        joinMillis = joinMillis,
    )

    private fun releasedLatch(): CountDownLatch = CountDownLatch(1).apply { countDown() }

    private fun awaitBrokerThreadsGone(name: String): Boolean {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            val alive = Thread.getAllStackTraces().keys.any { it.isAlive && it.name == name }
            if (!alive) return true
            Thread.sleep(25L)
        }
        return false
    }

    /** A transport whose connections are the ones the test offers; it ends when it is closed. */
    private class QueueTransport : ServiceTransport {
        private val queue = LinkedBlockingQueue<Any>()
        val closed = AtomicInteger(0)

        fun offer(connection: ServiceConnection) {
            queue.put(connection)
        }

        override fun accept(): ServiceConnection? = queue.take() as? ServiceConnection

        override fun close() {
            closed.incrementAndGet()
            queue.put(END)
        }

        private companion object {
            private val END = Any()
        }
    }

    /** A transport that ends at once and fails to close with the failure it was given. */
    private class FailingCloseTransport(private val failure: IOException) : ServiceTransport {
        val closed = AtomicInteger(0)

        override fun accept(): ServiceConnection? = null

        override fun close() {
            closed.incrementAndGet()
            throw failure
        }
    }

    /** A transport that fails every accept, as a transport that can no longer accept does. */
    private class FailingTransport : ServiceTransport {
        val closed = AtomicInteger(0)

        override fun accept(): ServiceConnection? = throw IOException("the transport is down at /private/path")

        override fun close() {
            closed.incrementAndGet()
        }
    }

    /** One connection that reads what it was given, records what is written and says when it is closed. */
    private class ConnectionDouble(
        private val reading: ServiceRead,
        private val failReads: Boolean = false,
    ) : ServiceConnection {
        val written: MutableList<String> = CopyOnWriteArrayList()
        private val closedLatch = CountDownLatch(1)

        override fun readLine(maxBytes: Int, deadlineMillis: Long): ServiceRead {
            check(!failReads) { "read failed on $SECRET_WORD" }
            return reading
        }

        override fun writeLine(line: String) {
            written += line
        }

        override fun close() {
            closedLatch.countDown()
        }

        fun awaitClosed() {
            assertTrue(closedLatch.await(10, TimeUnit.SECONDS), "the broker closes every connection it served")
        }
    }

    /** A store that holds one credential and can hold its answer until released, past interruptions. */
    private class QueueTransportProvider(
        private val release: CountDownLatch,
        private val entered: CountDownLatch? = null,
    ) : CredentialProvider {
        override val providerId: String = "contract-store-double"

        override fun resolve(id: CredentialsId): SecretHandle = error("the broker resolves credentials, not handles")

        override fun resolveToCredential(id: CredentialsId): Credential {
            entered?.countDown()
            awaitHeld(release)
            if (id.value != "deploy-key") throw SecretStoreTamperException("not held")
            return SecretText(id, bytes = "the-bytes-the-store-holds".toByteArray())
        }

        override fun close() = Unit
    }

    /** A tool port that answers releases at once, or holds them until released, past interruptions. */
    private class CountingToolPort(
        private val release: CountDownLatch? = null,
        private val entered: CountDownLatch? = null,
    ) : ToolBrokerPort {
        val releases = AtomicInteger(0)

        override fun acquire(
            requirement: dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement,
            idempotencyKey: String,
            acquisitionOrdinal: Long,
        ): ToolResolution = error("not asked in these rows")

        override fun release(idempotencyKey: String): Boolean {
            entered?.countDown()
            release?.let { awaitHeld(it) }
            releases.incrementAndGet()
            return true
        }
    }

    private companion object {
        private const val TOKEN: String = "dG9rZW4tZGUtcHJ1ZWJhLTAxMjM0NTY3ODlhYmNkZWY"
        private const val SECRET_WORD: String = "s3cr3t-in-message"

        /** How long the rows about waiting let a closing step run before naming it still running. */
        private const val CONTROLLED_JOIN_MILLIS: Long = 100L

        /** Waits for [latch] without hearing an interruption, as a held request does. */
        private fun awaitHeld(latch: CountDownLatch) {
            var held = false
            while (!held) {
                try {
                    held = latch.await(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    // A held request does not hear the interruption; the join bounds the close.
                }
            }
        }
    }
}
