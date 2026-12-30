package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.service.ServiceProviderReference
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.durable.DurableTaskRuntime
import dev.rubentxu.pipeline.v2.domain.durable.ExecutionOutputSink
import dev.rubentxu.pipeline.v2.domain.durable.OutputChunk
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionRequest
import dev.rubentxu.pipeline.v2.domain.durable.TaskExecutionResult
import dev.rubentxu.pipeline.v2.domain.durable.TaskSpec
import dev.rubentxu.pipeline.v2.runtime.durable.RunOwnerId
import dev.rubentxu.pipeline.v2.dsl.RunInputs
import dev.rubentxu.pipeline.v2.dsl.RunInputsRefusal
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The supervisor of the runs the service starts.
 *
 * ## The guarantee under trial
 *
 * That the service answers "started" only when the run OWNS ITSELF, and
 * that it answers with the run's OWN identity and not with the identity of
 * the supervision. The evidence of ownership is the receipt the child prints
 * right after it takes its lease, so a run that was refused by the product,
 * a run that died before it owned itself and a run that did not own itself in
 * time are three refusals with three names, and none of them is a success.
 *
 * ## The capacity this serves
 *
 * A client that starts a run over the socket needs to know whether the run
 * EXISTS before it watches it: a client told "started" for a run that never
 * took its lease would watch a run that will never answer, and a client told
 * "started" with the supervision's id would watch a run that does not exist.
 *
 * ## Why the port is faked here
 *
 * The supervisor's own behaviour is about the CONVERSATION with the port:
 * what it asks for, when it believes the answer, and what it does when the
 * answer never comes. Whether a real process starts and prints a receipt is
 * a fact about the machine, and the integration lane is where it is observed.
 *
 * ## Why the fake child ECHOES the correlation
 *
 * Because that is what a real child does: it prints the correlation it was
 * given. A fake that printed a constant would make the receipt of every
 * launch look like the receipt of another request, and the check that the
 * receipt IS this request's could not be told apart from the check that it
 * is not.
 *
 * ## What this does not freeze
 *
 * The argv of the child, the identity the child mints for its run, and the
 * words of the sentences the refusals carry: only the NAMES are the
 * contract.
 */
class ServiceRunSupervisorTest {

    @Test
    fun `a run that owns itself is accepted with the identity the child printed`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts"))

        val accepted = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, outcome)
        assertEquals(RUN_ID, accepted.runId, "the answer carries the run's own identity")
        assertEquals(correlationOf(port.requests.single()), accepted.correlationId)
        assertEquals(OWNER_ID, accepted.ownerId)
        assertEquals(1700L, accepted.startedAtMs)
    }

    @Test
    fun `a start whose claim cannot be written is refused and no process is launched`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        // The record of the starts lives in a directory that is NOT there: the
        // claim of the key cannot be written, and a start that cannot be
        // remembered is a start that cannot be promised.
        val reading = ServiceStartRegistry.read(root.resolve("absent").resolve(ServiceStartRegistry.FILE_NAME))
        val registry = assertInstanceOf(ServiceStartRegistryReading.Read::class.java, reading).registry
        val supervisor = supervisor(root, port, registry = registry)

        val outcome = supervisor.start(request("build.kts", key = "key-1"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            "the-start-cannot-be-recorded",
            (refused.refusal as ServiceRefusal.RunStartRefused).reason,
            "the refusal names the fact: the key could not be claimed, so nothing was started",
        )
        assertEquals(
            0,
            port.requests.size,
            "no child was launched for a start that could not be remembered",
        )
    }

    @Test
    fun `a name that does not resolve is refused and no process is launched`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("nothing.kts"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.ScriptNotAdmitted("nothing.kts"),
            refused.refusal,
            "a name that names nothing is refused by name",
        )
        assertEquals(0, port.requests.size, "no child was launched for a name that does not resolve")
    }

    @Test
    fun `a locally invalid parameter is refused by its local rule and no child is launched`(
        @TempDir root: Path,
    ) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(
            request(
                "build.kts",
                parameters = mapOf("repo" to "acme/app", "flag" to "yes", "branch" to "main"),
                contract = listOf(
                    ParameterSpec(name = "repo", type = RunInputs.TYPE_STRING),
                    ParameterSpec(name = "flag", type = RunInputs.TYPE_BOOLEAN),
                    ParameterSpec(
                        name = "branch",
                        type = RunInputs.TYPE_DYNAMIC,
                        options = ParameterOptionSource(
                            providerId = "git-repository",
                            dependencies = listOf(OptionDependency("repo", RunInputs.TYPE_STRING)),
                        ),
                    ),
                ),
            ),
        )

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        val expected = RunInputsRefusal.TheValueHasTheWrongType("flag", RunInputs.TYPE_BOOLEAN)
        assertEquals(
            ServiceRefusal.ParametersRefused(expected.reason, expected.detail),
            refused.refusal,
            "the service did not name the local rule before asking any provider",
        )
        assertEquals(0, port.requests.size, "no child was launched for a locally refused start")
    }

    @Test
    fun `a child that dies before it owns itself is refused`(@TempDir root: Path) {
        val port = FakePort { _, _ -> Unit }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "the-child-died",
                "the run ended before it owned itself; the operator's log says why",
            ),
            refused.refusal,
            "a child that said nothing is not a run that started",
        )
    }

    @Test
    fun `a child whose execution fails says why in the close the supervisor asks for`(@TempDir root: Path) {
        // The child owns itself BEFORE it fails: a child that dies before it owns
        // itself is REFUSED, and a refusal is not a run that ended. The latch is
        // what orders the two facts —the run is registered before the failure
        // arrives— so the closer is asked about a run it can name.
        val fails = CountDownLatch(1)
        val port = FakePort { request, sink ->
            sink.append(receiptOf(request))
            if (!fails.await(5, TimeUnit.SECONDS)) {
                // The lane never released the child: the failure this row is
                // about did not happen, and the close the supervisor asks for is
                // about a child that is still alive.
                throw IOException("the lane did not release the child to fail")
            }
            throw IOException("error=0, Cannot allocate memory")
        }
        val closer = RecordingCloser()
        val supervisor = supervisor(root, port, closer = closer)

        val outcome = supervisor.start(request("build.kts"))

        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            outcome,
            "the run owned itself before it failed",
        )
        fails.countDown()
        awaitNoRunInFlight(supervisor)

        val end = closer.endOf(RUN_ID)
        val failed = assertInstanceOf(
            SupervisedRunEnd.Failed::class.java,
            end,
            "the child that failed is not a child that ended: the close says $end",
        )
        assertEquals(
            "IOException: error=0, Cannot allocate memory",
            failed.cause,
            "the close says WHAT failed, in the words of the failure itself: a close that " +
                "names no cause is a run that failed for no reason the reader can see",
        )
        assertTrue(
            failed.diagnostic().message.contains("Cannot allocate memory"),
            "the diagnostic a reader of the run sees names the cause: ${failed.diagnostic().message}",
        )
    }

    @Test
    fun `a run that refuses to launch is refused`(@TempDir root: Path) {
        val port = FakePort { _, sink -> sink.append(refusedReceipt("the-script-does-not-compile")) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "the-run-refused",
                "the run refused to start; the operator's log says why",
            ),
            refused.refusal,
            "the product's own refusal is not a success",
        )
    }

    @Test
    fun `a child that does not own itself in time is refused`(@TempDir root: Path) {
        val port = FakePort { _, _ -> delay(30_000L) }
        val supervisor = supervisor(root, port, startDeadlineMillis = 150L)

        val outcome = supervisor.start(request("build.kts"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "no-ownership-in-time",
                "the run did not own itself in time; the operator's log says why",
            ),
            refused.refusal,
            "a run that says nothing in time is not a run that started",
        )
    }

    @Test
    fun `a receipt that belongs to another request is refused`(@TempDir root: Path) {
        val port = FakePort { _, sink -> sink.append(receipt(RUN_ID, "corr-of-another-request", OWNER_ID)) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "the-receipt-is-not-ours",
                "the receipt of the launch belongs to another request; " +
                    "the operator's log says why",
            ),
            refused.refusal,
            "a receipt that does not carry this request's correlation proves nothing",
        )
    }

    @Test
    fun `a receipt written by the producer encoder is accepted`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(encodedReceiptOf(request)) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts"))

        val accepted = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, outcome)
        assertEquals(RUN_ID, accepted.runId)
        assertEquals(correlationOf(port.requests.single()), accepted.correlationId)
        assertEquals(OWNER_ID, accepted.ownerId)
        assertEquals(1700L, accepted.startedAtMs)
    }

    @Test
    fun `output that is not a receipt does not hide the receipt`(@TempDir root: Path) {
        // The child's output holds more than the receipt: plain lines and
        // documents of another schema are the run's own output, and the
        // watcher keeps looking past them.
        val port = FakePort { request, sink ->
            sink.append(OutputChunk.stdout("the child is warming up\n".toByteArray()))
            sink.append(OutputChunk.stdout((("""{"schema":"another/1","status":"Launched"}""" + "\n")).toByteArray()))
            sink.append(receiptOf(request))
        }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts"))

        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            outcome,
            "noise before the receipt is noise, and the receipt still counts",
        )
    }

    @Test
    fun `a receipt with an unknown status never completes the reservation`(@TempDir root: Path) {
        // Every field is in place and the correlation is this request's: the
        // ONLY defect is the status, which the producer never writes. A
        // reader that believed any other status would start a run that no
        // producer launched.
        val port = FakePort { request, sink ->
            sink.append(launchLine(correlationOf(request), status = "Running"))
        }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts", key = "key-1"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "the-receipt-is-invalid",
                "the receipt of the launch is not one the producer writes; " +
                    "the operator's log says why",
            ),
            refused.refusal,
            "an unknown status is an invalid receipt, not a launch",
        )
        assertInstanceOf(
            ServiceStartClaim.Owner::class.java,
            registryAt(root).claim("key-1", DIGEST, CORRELATION),
            "the key of a start refused for an invalid receipt is free again",
        )
    }

    @Test
    fun `a receipt field of the wrong type never completes the reservation`(@TempDir root: Path) {
        // The producer writes startedAtMs as a number: as a string the line
        // is not a receipt the producer wrote, whatever its other fields say.
        val port = FakePort { request, sink ->
            sink.append(launchLine(correlationOf(request), status = "Launched", startedAtMsJson = "\"1700\""))
        }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts", key = "key-1"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            "the-receipt-is-invalid",
            (refused.refusal as ServiceRefusal.RunStartRefused).reason,
            "a field of the wrong type makes the receipt invalid, not launched",
        )
        assertInstanceOf(
            ServiceStartClaim.Owner::class.java,
            registryAt(root).claim("key-1", DIGEST, CORRELATION),
            "the key of a start refused for an invalid receipt is free again",
        )
    }

    @Test
    fun `a refused start gives slot broker and key back exactly once`(@TempDir root: Path) {
        val refused = AtomicBoolean(true)
        val brokers = RunBrokerFactory(root.resolve("brokers"), provider = null) { emptySet() }
        val port = FakePort { request, sink ->
            if (refused.get()) {
                sink.append(refusedReceipt("the-script-does-not-compile"))
            } else {
                sink.append(receiptOf(request))
            }
        }
        val supervisor = supervisor(root, port, maxSupervisedRuns = 1, brokers = brokers)

        val outcome = supervisor.start(request("build.kts", key = "key-1"))

        val refusedOutcome = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            "the-run-refused",
            (refusedOutcome.refusal as ServiceRefusal.RunStartRefused).reason,
        )
        awaitNoRunInFlight(supervisor)
        assertEquals(
            0,
            supervisor.supervisedRunsInFlight(),
            "the only slot of the budget went back once: a double release would drive the count below zero",
        )
        val brokersRoot = root.resolve("brokers")
        val leftBehind = if (Files.isDirectory(brokersRoot)) {
            Files.list(brokersRoot).use { stream -> stream.toList() }
        } else {
            emptyList()
        }
        assertTrue(
            leftBehind.isEmpty(),
            "the broker of a refused start was closed: $leftBehind",
        )

        // Repaired, the SAME key and the SAME request are asked again: a
        // reservation left behind would answer with a conflict or with the
        // budget instead of launching.
        refused.set(false)
        val retried = supervisor.start(request("build.kts", key = "key-1"))

        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            retried,
            "nothing was left reserved for a start that was refused",
        )
        awaitNoRunInFlight(supervisor)
    }

    @Test
    fun `a child thread that cannot be started gives slot broker and key back exactly once`(
        @TempDir root: Path,
    ) {
        // The start of the child thread itself fails, after the key was claimed,
        // the only slot of the budget was taken and the broker of the run was
        // opened, and before the child thread could take the launch. The
        // ownership is the one that gives each reservation back, exactly once:
        // a leak would refuse the retry with the budget or the key, and a
        // double release would drive the count below zero.
        val failStart = AtomicBoolean(true)
        val brokers = RunBrokerFactory(root.resolve("brokers"), provider = null) { emptySet() }
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(
            root,
            port,
            maxSupervisedRuns = 1,
            brokers = brokers,
            startChildThread = { thread ->
                if (failStart.get()) throw IllegalStateException("no thread for this child") else thread.start()
            },
        )

        val refused = assertInstanceOf(
            ServiceStartOutcome.Refused::class.java,
            supervisor.start(request("build.kts", key = "key-1")),
        )
        val refusal = assertInstanceOf(ServiceRefusal.RunStartRefused::class.java, refused.refusal)

        assertEquals("the-child-could-not-be-launched", refusal.reason)
        assertTrue(
            refusal.detail.contains("no thread for this child"),
            "the first cause travels in the refusal: ${refusal.detail}",
        )
        assertEquals(
            0,
            supervisor.supervisedRunsInFlight(),
            "the only slot of the budget went back once: a double release would drive the count below zero",
        )
        assertFalse(
            supervisor.hasLiveSupervisedChildren(),
            "the registration of a thread that never started was undone at the gate",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched")
        val brokersRoot = root.resolve("brokers")
        val leftBehind = if (Files.isDirectory(brokersRoot)) {
            Files.list(brokersRoot).use { stream -> stream.toList() }
        } else {
            emptyList()
        }
        assertTrue(leftBehind.isEmpty(), "the broker of a launch that never transferred was closed: $leftBehind")

        // Repaired, the SAME key and the SAME request are asked again: a
        // reservation left behind would answer with a conflict or with the
        // budget instead of launching.
        failStart.set(false)
        val retried = supervisor.start(request("build.kts", key = "key-1"))

        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            retried,
            "nothing was left reserved for a launch whose thread could not be started",
        )
        awaitNoRunInFlight(supervisor)
    }

    @Test
    fun `the budget of supervised runs is a budget`(@TempDir root: Path) {
        val port = FakePort { request, sink ->
            sink.append(receiptOf(request))
            delay(30_000L)
        }
        val supervisor = supervisor(root, port, maxSupervisedRuns = 1)

        val first = supervisor.start(request("build.kts"))
        val second = supervisor.start(request("other.kts"))

        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            first,
            "the first run took the only slot of the budget",
        )
        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, second)
        assertEquals(
            ServiceRefusal.TooManySupervisedRuns,
            refused.refusal,
            "a service that watches one run at a time refuses the second one",
        )
    }

    @Test
    fun `a run that ended gives its slot of the budget back`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port, maxSupervisedRuns = 1)

        val first = supervisor.start(request("build.kts"))
        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            first,
            "the first run took the only slot of the budget",
        )

        awaitNoRunInFlight(supervisor)

        val second = supervisor.start(request("other.kts"))
        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            second,
            "a run that ended gives its slot back: a budget that leaks refuses every " +
                "run after the fourth, for ever",
        )
    }

    @Test
    fun `a failure between admission and launch leaves no reservation behind`(@TempDir root: Path) {
        // The supervision root is a FILE: the script is admitted, the key is
        // claimed and the only slot of the budget is taken, and then the
        // snapshot cannot be written.
        Files.writeString(root.resolve("supervisions"), "not a directory")
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port, maxSupervisedRuns = 1)

        val refused = supervisor.start(request("build.kts", key = "order-42"))

        val refusal = assertInstanceOf(
            ServiceRefusal.RunConfigurationRefused::class.java,
            assertInstanceOf(ServiceStartOutcome.Refused::class.java, refused).refusal,
        )
        assertEquals("the-configuration-cannot-be-written", refusal.reason)
        assertEquals(
            0,
            supervisor.supervisedRunsInFlight(),
            "the slot taken before the failure went back",
        )

        // Repaired, the SAME request is asked again: a reservation left
        // behind would answer with a conflict (the key) or with the budget
        // (the slot) instead of launching.
        Files.delete(root.resolve("supervisions"))
        val retried = supervisor.start(request("build.kts", key = "order-42"))

        assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            retried,
            "nothing was left reserved for a run that never started",
        )
        awaitNoRunInFlight(supervisor)
    }

    @Test
    fun `an unexpected failure opening the broker is refused and leaves no reservation behind`(@TempDir root: Path) {
        // The grants lookup is the broker opening's own door: it fails with a
        // failure that is NOT the broker's named one, after the key was
        // claimed and the only slot of the budget was taken. The start owes
        // the client a refusal that names the first cause, and owes the
        // budget and the key their release: an exception escaping to the
        // caller would leave both reservations taken by a run that never
        // started.
        val brokers = RunBrokerFactory(root.resolve("brokers"), provider = null) {
            throw IllegalStateException("the grants store is down")
        }
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port, maxSupervisedRuns = 1, brokers = brokers)

        val refused = assertInstanceOf(
            ServiceStartOutcome.Refused::class.java,
            supervisor.start(request("build.kts", key = "key-1")),
        )
        val refusal = assertInstanceOf(ServiceRefusal.RunStartRefused::class.java, refused.refusal)

        assertEquals(
            "the-child-could-not-be-launched",
            refusal.reason,
            "an unexpected failure before the child exists is a refusal, not an exception",
        )
        assertTrue(
            refusal.detail.contains("the grants store is down"),
            "the first cause travels in the refusal: ${refusal.detail}",
        )
        assertEquals(0, supervisor.supervisedRunsInFlight(), "the slot taken before the failure went back")
        assertInstanceOf(
            ServiceStartClaim.Owner::class.java,
            registryAt(root).claim("key-1", DIGEST, CORRELATION),
            "the key of a start that never launched is free again",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched")
    }

    @Test
    fun `a failure after the broker opened closes the broker and leaves no reservation behind`(@TempDir root: Path) {
        // The shared archive names a path no filesystem accepts, so the step
        // that prepares the training file fails AFTER the broker of the run
        // was opened and BEFORE the child was launched. The lease that was
        // opened for nothing has to be closed, and the slot and the key have
        // to go back exactly once, as they do for a broker that never opened.
        val brokers = RunBrokerFactory(root.resolve("brokers"), provider = null) { emptySet() }
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(
            root,
            port,
            maxSupervisedRuns = 1,
            brokers = brokers,
            sharedArchive = "bad\u0000archive",
        )

        val refused = assertInstanceOf(
            ServiceStartOutcome.Refused::class.java,
            supervisor.start(request("build.kts", key = "key-1")),
        )
        val refusal = assertInstanceOf(ServiceRefusal.RunStartRefused::class.java, refused.refusal)

        assertEquals("the-child-could-not-be-launched", refusal.reason)
        assertEquals(0, supervisor.supervisedRunsInFlight(), "the slot taken before the failure went back")
        assertInstanceOf(
            ServiceStartClaim.Owner::class.java,
            registryAt(root).claim("key-1", DIGEST, CORRELATION),
            "the key of a start that never launched is free again",
        )
        val brokersRoot = root.resolve("brokers")
        val leftBehind = if (Files.isDirectory(brokersRoot)) {
            Files.list(brokersRoot).use { stream -> stream.toList() }
        } else {
            emptyList()
        }
        assertTrue(
            leftBehind.isEmpty(),
            "the broker opened for a run that never launched was closed: $leftBehind",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched")
    }

    @Test
    fun `a caller that waits for the same key reads the refusal the owner read`(@TempDir root: Path) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val port = FakePort { _, _ ->
            started.countDown()
            release.await()
        }
        val supervisor = supervisor(root, port, startDeadlineMillis = 30_000L)
        val owner = AtomicReference<ServiceStartOutcome>()

        val ownerThread = thread { owner.set(supervisor.start(request("build.kts", key = "key-1"))) }
        assertTrue(started.await(5, TimeUnit.SECONDS), "the owner launched the child")
        val waiterOutcome = AtomicReference<ServiceStartOutcome>()
        val waiterThread = thread {
            waiterOutcome.set(supervisor.start(request("build.kts", key = "key-1")))
        }
        val releaser = thread {
            awaitParked(waiterThread)
            release.countDown()
        }

        releaser.join()
        ownerThread.join(5_000L)
        waiterThread.join(5_000L)
        val waiter = checkNotNull(waiterOutcome.get()) { "the waiter never answered" }
        val ownerRefused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, owner.get())
        val waiterRefused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, waiter)
        assertEquals(
            ownerRefused.refusal,
            waiterRefused.refusal,
            "the two callers read the SAME fact: one start that failed, told the same way",
        )
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "the-child-died",
                "the run ended before it owned itself; the operator's log says why",
            ),
            waiterRefused.refusal,
            "the refusal is the one the owner read, with its NAME",
        )
    }

    @Test
    fun `a start that is interrupted is refused with a name and releases the key`(@TempDir root: Path) {
        val started = CountDownLatch(1)
        val port = FakePort { _, _ ->
            started.countDown()
            delay(30_000L)
        }
        val supervisor = supervisor(root, port, startDeadlineMillis = 30_000L)
        val registry = registryAt(root)
        val outcome = AtomicReference<ServiceStartOutcome>()

        val worker = thread { outcome.set(supervisor.start(request("build.kts", key = "key-1"))) }
        assertTrue(started.await(5, TimeUnit.SECONDS), "the child was launched")
        worker.interrupt()
        worker.join(5_000L)

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome.get())
        assertEquals(
            ServiceRefusal.RunStartRefused(
                "the-start-was-interrupted",
                "the service stopped while the run was starting",
            ),
            refused.refusal,
            "an interruption is a refusal with a name, and not a connection closed without a line",
        )
        assertInstanceOf(
            ServiceStartClaim.Owner::class.java,
            registry.claim("key-1", DIGEST, CORRELATION),
            "a key whose start was interrupted is free again: nothing was started",
        )
    }

    @Test
    fun `the child of a run is ended when the run is cancelled`(@TempDir root: Path) {
        val ended = CountDownLatch(1)
        val port = FakePort { request, sink ->
            sink.append(receiptOf(request))
            try {
                delay(30_000L)
            } finally {
                ended.countDown()
            }
        }
        val supervisor = supervisor(root, port)

        val accepted = assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            supervisor.start(request("build.kts")),
        )

        val wasThere = supervisor.end(accepted.runId)

        assertTrue(wasThere, "the service watches the child it launched")
        assertTrue(
            ended.await(5, TimeUnit.SECONDS),
            "the child was ended through the port, which is what kills it",
        )
    }

    @Test
    fun `a run this service does not supervise has no child to end`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        assertFalse(
            supervisor.end("a-run-this-service-never-started"),
            "there is no child here, and the answer says so",
        )
    }

    @Test
    fun `a child that ended on its own is not there to be ended`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)
        val accepted = assertInstanceOf(
            ServiceStartOutcome.Accepted::class.java,
            supervisor.start(request("build.kts")),
        )

        awaitNoRunInFlight(supervisor)

        assertFalse(
            supervisor.end(accepted.runId),
            "a child that is over is not a child to end: the index is emptied when it dies",
        )
    }

    @Test
    fun `the same key with the same request answers with the same run`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        val first = supervisor.start(request("build.kts", key = "key-1"))
        val second = supervisor.start(request("build.kts", key = "key-1"))

        val one = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, first)
        val two = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, second)
        assertEquals(one, two, "a key means one run, and the retry gets the same one")
        assertEquals(1, port.requests.size, "the retry did not start a second child")
    }

    @Test
    fun `the same key with another request is a conflict`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)
        supervisor.start(request("build.kts", key = "key-1"))

        val outcome = supervisor.start(request("other.kts", key = "key-1"))

        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome)
        assertEquals(
            ServiceRefusal.IdempotencyConflict("key-1"),
            refused.refusal,
            "a key names a request, so the same key with another request is a conflict",
        )
    }

    @Test
    fun `the same key of another client is another run`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        val mine = supervisor.start(request("build.kts", key = "key-1", digest = DIGEST))
        val theirs = supervisor.start(request("build.kts", key = "key-1", digest = OTHER_DIGEST))

        val one = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, mine)
        val two = assertInstanceOf(ServiceStartOutcome.Accepted::class.java, theirs)
        assertNotEquals(
            one.correlationId,
            two.correlationId,
            "a key is a key OF A CLIENT: two clients that choose the same word are two runs",
        )
        assertEquals(2, port.requests.size, "both clients started a run of their own")
    }

    @Test
    fun `the supervision carries its own identity and not the run's`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        supervisor.start(request("build.kts"))

        val request = port.requests.single()
        assertTrue(
            request.opId.startsWith("sup-"),
            "the supervision has an identity of its own: ${request.opId}",
        )
        assertEquals(
            request.opId,
            request.runId.value,
            "the port's request names the SUPERVISION, and the run's own id is the child's",
        )
    }

    @Test
    fun `the child is asked to run in the directory of its script`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        supervisor.start(request("build.kts"))

        val request = port.requests.single()
        assertEquals(
            Files.createDirectories(root.resolve("scripts")).toRealPath().toString(),
            request.workspaceRoot,
            "the child works where its script is, so a script that reads a file next to itself finds it",
        )
    }

    @Test
    fun `the argv of the child carries the store, the control root and the script`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        supervisor.start(request("build.kts"))

        val argv = (port.requests.single().task as TaskSpec.ExecTask).argv
        assertEquals("/usr/bin/java", argv.first())
        assertTrue(argv.contains("--db"), "the child writes in the store the service reads")
        assertTrue(argv.contains("/tmp/store.db"), "the store is ABSOLUTE, because the child is elsewhere")
        assertTrue(argv.contains("--control-root"))
        assertTrue(argv.contains("/tmp/control"), "the control root is ABSOLUTE too")
        assertTrue(argv.contains("--isolated"), "a run with no workspace is isolated")
        assertTrue(argv.last().endsWith("build.kts"), "the script is the last word of the argv")
    }

    @Test
    fun `a start that names a credential provider of a service that does not serve them is refused`(
        @TempDir root: Path,
    ) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(root, port)

        val outcome = supervisor.start(request("build.kts", credentialProvider = "controller"))

        val refusal = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome).refusal
        assertEquals(
            "credential-sessions-not-composed",
            assertInstanceOf(ServiceRefusal.CredentialProviderRefused::class.java, refusal).reason,
            "a capability nobody asked for is refused by name",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched for a start that was refused")
    }

    @Test
    fun `a start that names a credential provider no live session backs is refused`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(
            root,
            port,
            credentialSessions = CredentialProviderSessions(),
            brokers = connectedBrokers(root),
        )

        val outcome = supervisor.start(request("build.kts", credentialProvider = "controller"))

        val refusal = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome).refusal
        assertEquals(
            "provider-not-registered",
            assertInstanceOf(ServiceRefusal.CredentialProviderRefused::class.java, refusal).reason,
            "no controller of this client holds that name",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched for a start that was refused")
    }

    @Test
    fun `a start that names a credential provider of another client is refused`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val sessions = CredentialProviderSessions()
        sessions.register(OTHER_DIGEST, "controller")
        val supervisor = supervisor(root, port, credentialSessions = sessions, brokers = connectedBrokers(root))

        val outcome = supervisor.start(request("build.kts", credentialProvider = "controller"))

        val refusal = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome).refusal
        assertEquals(
            "provider-not-registered",
            assertInstanceOf(ServiceRefusal.CredentialProviderRefused::class.java, refusal).reason,
            "the name belongs to the credential that registered it",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched for a start that was refused")
    }

    @Test
    fun `a start that names an illegal credential provider is refused`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val sessions = CredentialProviderSessions()
        sessions.register(DIGEST, "controller")
        val supervisor = supervisor(root, port, credentialSessions = sessions, brokers = connectedBrokers(root))

        val outcome = supervisor.start(request("build.kts", credentialProvider = "not a name"))

        val refusal = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome).refusal
        assertEquals(
            "credential-provider-name-illegal",
            assertInstanceOf(ServiceRefusal.CredentialProviderRefused::class.java, refusal).reason,
            "the name of a provider is not a text the client writes",
        )
        assertTrue(port.requests.isEmpty(), "no child was launched for a start that was refused")
    }

    @Test
    fun `a start that names a credential provider of this client goes on`(@TempDir root: Path) {
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val sessions = CredentialProviderSessions()
        sessions.register(DIGEST, "controller")
        val supervisor = supervisor(root, port, credentialSessions = sessions, brokers = connectedBrokers(root))

        val outcome = supervisor.start(request("build.kts", credentialProvider = "controller"))

        assertInstanceOf(ServiceStartOutcome.Accepted::class.java, outcome, "the run went on")
        assertEquals(1, port.requests.size, "and its child was launched")
    }

    /**
     * The time left of a shutdown budget, read from a clock made by hand.
     *
     * The budget is one number with one deadline: what is left shrinks as
     * the reading approaches the deadline, and a reading past it owes
     * nothing — never a negative time a join could be handed.
     */
    @Test
    fun `the shutdown budget left shrinks to zero at the deadline and never below`() {
        assertEquals(
            500L,
            ServiceRunSupervisor.shutdownRemainingMillis(
                deadlineMillis = 1_500L,
                nowMillis = 1_000L,
            ),
            "half a budget spent leaves the other half",
        )
        assertEquals(
            0L,
            ServiceRunSupervisor.shutdownRemainingMillis(
                deadlineMillis = 1_000L,
                nowMillis = 1_000L,
            ),
            "at the deadline nothing is left",
        )
        assertEquals(
            0L,
            ServiceRunSupervisor.shutdownRemainingMillis(
                deadlineMillis = 1_000L,
                nowMillis = 2_500L,
            ),
            "past the deadline the remainder is zero and not negative",
        )
    }

    /**
     * A child that blocks on a latch and ignores every interruption: it
     * owns itself, then refuses to end until [release] opens. Each refusal
     * of an interruption is signalled on [interrupted].
     */
    private fun interruptIgnoringChild(
        release: CountDownLatch,
        started: CountDownLatch,
        interrupted: CountDownLatch,
        sequence: AtomicInteger,
    ): suspend (TaskExecutionRequest, ExecutionOutputSink) -> Unit = { request, sink ->
        sink.append(
            receipt(
                "run-blocked-${sequence.incrementAndGet()}",
                correlationOf(request),
                OWNER_ID,
            ),
        )
        started.countDown()
        var released = false
        while (!released) {
            try {
                release.await()
                released = true
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
    }

    /**
     * Starts [count] children blocked in [interruptIgnoringChild] and
     * returns them with the supervisor that watches them.
     */
    private fun blockedChildren(
        root: Path,
        count: Int,
        release: CountDownLatch,
        interrupted: CountDownLatch,
        shutdownWaitMillis: Long,
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ): ServiceRunSupervisor {
        val started = CountDownLatch(count)
        val sequence = AtomicInteger(0)
        val port = FakePort(
            interruptIgnoringChild(release, started, interrupted, sequence),
        )
        val supervisor = supervisor(
            root,
            port,
            shutdownWaitMillis = shutdownWaitMillis,
            monotonicMillis = monotonicMillis,
        )
        repeat(count) {
            assertInstanceOf(
                ServiceStartOutcome.Accepted::class.java,
                supervisor.start(request("build.kts")),
                "the blocked child owns itself before it blocks",
            )
        }
        assertTrue(
            started.await(5, TimeUnit.SECONDS),
            "every blocked child reached its block",
        )
        return supervisor
    }

    /**
     * Several children that will not end share ONE shutdown budget.
     *
     * The wait for the first blocked child spends the budget of the ones
     * behind it, so the whole stop takes the budget once — not once per
     * child. When the budget runs out, every child that outlived it is
     * interrupted, told as a cleanup diagnosis, and KEPT in flight: a
     * child that has not ended is not closed, and nobody says it is.
     * A stop asked again after they end joins what is left and the
     * children give their slots back.
     */
    @Test
    fun `a stop spends one shared budget on every blocked child and keeps the survivors`(@TempDir root: Path) {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(4)
        val supervisor = blockedChildren(
            root,
            count = 4,
            release = release,
            interrupted = interrupted,
            shutdownWaitMillis = 500L,
        )
        try {
            val began = System.nanoTime()
            supervisor.close()
            val elapsed = (System.nanoTime() - began) / 1_000_000L

            assertTrue(
                elapsed < 1_300L,
                "the stop waited one budget for four children, not four budgets: ${elapsed}ms",
            )
            assertTrue(
                elapsed >= 450L,
                "the stop really waited for the children: ${elapsed}ms",
            )
            assertTrue(
                interrupted.await(5, TimeUnit.SECONDS),
                "every child that outlived the budget was interrupted",
            )
            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "a child that has not ended is still there to be asked about",
            )
            assertEquals(
                4,
                supervisor.supervisedRunsInFlight(),
                "no slot was given back: no child ended",
            )
            assertEquals(
                List(4) { CleanupFailure("shutdown-wait", "ShutdownDeadlineExceeded") },
                supervisor.cleanupDiagnosis().retained,
                "each survivor was told once, by the step that waited for it",
            )
        } finally {
            release.countDown()
        }

        supervisor.close()

        assertFalse(
            supervisor.hasLiveSupervisedChildren(),
            "once released, every child ended",
        )
        awaitNoRunInFlight(supervisor)
    }

    /**
     * A fake clock that spends the whole budget before the first join.
     *
     * The deadline is read from the first reading and every reading after
     * it is past the deadline, so no child is joined at all: the stop
     * returns at once, interrupts the survivors and keeps them in flight.
     * The budget a fake clock can spend is the budget the real one would
     * have spent waiting.
     */
    @Test
    fun `a clock that jumps past the deadline spends the budget before any child is joined`(@TempDir root: Path) {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val readings = AtomicInteger(0)
        val supervisor = blockedChildren(
            root,
            count = 1,
            release = release,
            interrupted = interrupted,
            shutdownWaitMillis = 5_000L,
            monotonicMillis = {
                if (readings.incrementAndGet() == 1) 0L else 1_000_000L
            },
        )
        try {
            val began = System.nanoTime()
            supervisor.close()
            val elapsed = (System.nanoTime() - began) / 1_000_000L

            assertTrue(
                elapsed < 2_000L,
                "the fake clock spent the five seconds, so the stop did not: ${elapsed}ms",
            )
            assertTrue(
                interrupted.await(5, TimeUnit.SECONDS),
                "the survivor was interrupted even though nobody joined it",
            )
            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "the child that outlived the spent budget is kept, not dropped",
            )
        } finally {
            release.countDown()
        }

        supervisor.close()
        awaitNoRunInFlight(supervisor)
    }

    /**
     * The thread that stops the service is itself interrupted.
     *
     * The join in flight is abandoned, the children behind it are not
     * joined against a budget nobody is awake to spend, the survivors
     * are interrupted and kept — and the interrupt status travels back
     * to the caller, whose fact it is.
     */
    @Test
    fun `an interrupted stop abandons the join, keeps the survivors and restores the interrupt`(@TempDir root: Path) {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val supervisor = blockedChildren(
            root,
            count = 1,
            release = release,
            interrupted = interrupted,
            shutdownWaitMillis = 30_000L,
        )
        val returned = AtomicBoolean(false)
        val statusRestored = AtomicBoolean(false)
        val closer = thread {
            supervisor.close()
            statusRestored.set(Thread.currentThread().isInterrupted)
            returned.set(true)
        }
        try {
            awaitParked(closer)
            closer.interrupt()
            closer.join(5_000L)

            assertTrue(returned.get(), "the interrupted stop returned")
            assertTrue(
                statusRestored.get(),
                "the caller reads its own interruption in its status",
            )
            assertTrue(
                interrupted.await(5, TimeUnit.SECONDS),
                "the survivor was interrupted when the stop was abandoned",
            )
            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "the survivor is kept in flight, not dropped",
            )
            assertEquals(
                listOf(CleanupFailure("shutdown-wait", "InterruptedException")),
                supervisor.cleanupDiagnosis().retained,
                "the survivor the abandoned stop left behind was told, and told apart from a deadline",
            )
        } finally {
            release.countDown()
        }

        supervisor.close()
        awaitNoRunInFlight(supervisor)
    }

    /**
     * Two stops asked at the same time.
     *
     * They are serialized: the second waits for the first and reads the
     * state it left, so the children are joined against budgets computed
     * one after the other and the survivors are the same children, kept
     * once, told by each stop that found them alive.
     */
    @Test
    fun `two stops at once are serialized and keep the same survivors`(@TempDir root: Path) {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val supervisor = blockedChildren(
            root,
            count = 1,
            release = release,
            interrupted = interrupted,
            shutdownWaitMillis = 400L,
        )
        val firstReturned = AtomicBoolean(false)
        val secondReturned = AtomicBoolean(false)
        val first = thread {
            supervisor.close()
            firstReturned.set(true)
        }
        val second = thread {
            supervisor.close()
            secondReturned.set(true)
        }
        try {
            first.join(10_000L)
            second.join(10_000L)

            assertTrue(firstReturned.get(), "the first stop returned")
            assertTrue(secondReturned.get(), "the second stop returned")
            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "the child both stops found alive is still kept",
            )
            assertEquals(
                1,
                supervisor.supervisedRunsInFlight(),
                "and its slot was never given back",
            )
            val retained = supervisor.cleanupDiagnosis().retained
            assertTrue(
                retained.isNotEmpty() &&
                    retained.all {
                        it == CleanupFailure("shutdown-wait", "ShutdownDeadlineExceeded")
                    },
                "every telling names the step that waited: $retained",
            )
        } finally {
            release.countDown()
        }

        supervisor.close()
        awaitNoRunInFlight(supervisor)
    }

    /**
     * A start paused before its child is launched meets a closing supervisor.
     *
     * The start is held inside its preparation —before any thread exists—
     * while the supervisor closes. The closing stops the admission and
     * waits its budget for the reservation it cannot drain; once the start
     * resumes, the reservation is revoked instead of launching: no child
     * reaches the port, the slot comes back, and a start asked afterwards
     * is refused because the admission stayed stopped.
     */
    @Test
    fun `a start paused before its child launches is revoked by a closing supervisor and never reaches the port`(
        @TempDir root: Path,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(
            root,
            port,
            configurations = BlockingResolver(entered, release),
            shutdownWaitMillis = 400L,
        )
        val outcome = AtomicReference<ServiceStartOutcome?>()
        val starter = thread { outcome.set(supervisor.start(pausedRequest())) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the start reached its pause before any child existed")
            val began = System.nanoTime()
            supervisor.close()
            val elapsed = (System.nanoTime() - began) / 1_000_000L

            assertTrue(
                elapsed >= 350L,
                "the closing waited its budget for the reservation it could not drain: ${elapsed}ms",
            )
            assertEquals(
                listOf(CleanupFailure("shutdown-wait", "ShutdownDeadlineExceeded")),
                supervisor.cleanupDiagnosis().retained,
                "the reservation the deadline left behind was told once, as a deadline",
            )
            assertFalse(
                supervisor.hasLiveSupervisedChildren(),
                "no child thread exists: the pause is before the launch, not inside a child",
            )
            assertTrue(
                supervisor.hasPendingStartup(),
                "the paused start is still counted while the closing cannot drain it",
            )
        } finally {
            release.countDown()
        }
        starter.join(5_000L)

        assertFalse(starter.isAlive, "the revoked start returned instead of launching")
        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome.get())
        assertEquals(
            "the-service-is-closing",
            (refused.refusal as ServiceRefusal.RunStartRefused).reason,
            "the paused reservation was revoked by the closing, not launched through it",
        )
        assertEquals(
            0,
            synchronized(port.requests) { port.requests.size },
            "no child reached the port after the closing began",
        )
        assertEquals(
            0,
            supervisor.supervisedRunsInFlight(),
            "the revoked reservation gave its slot of the budget back",
        )
        assertFalse(
            supervisor.hasPendingStartup(),
            "the revoked reservation is no longer counted once its start has ended",
        )
        val after = assertInstanceOf(
            ServiceStartOutcome.Refused::class.java,
            supervisor.start(request("build.kts")),
        )
        assertEquals(
            "the-service-is-closing",
            (after.refusal as ServiceRefusal.RunStartRefused).reason,
            "the admission stayed stopped after the closing",
        )
    }

    /**
     * A closing interrupted while a start is still paused.
     *
     * The stop that is interrupted tells the reservation it could not drain
     * as an interruption —never as a deadline— and restores its own
     * interrupt status. The paused start is still revoked when it resumes:
     * an interrupted closing does not reopen the admission.
     */
    @Test
    fun `an interrupted close tells the paused reservation apart from a deadline and still revokes it`(
        @TempDir root: Path,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val port = FakePort { request, sink -> sink.append(receiptOf(request)) }
        val supervisor = supervisor(
            root,
            port,
            configurations = BlockingResolver(entered, release),
            shutdownWaitMillis = 30_000L,
        )
        val outcome = AtomicReference<ServiceStartOutcome?>()
        val starter = thread { outcome.set(supervisor.start(pausedRequest())) }
        val returned = AtomicBoolean(false)
        val statusRestored = AtomicBoolean(false)
        val closer = thread {
            supervisor.close()
            statusRestored.set(Thread.currentThread().isInterrupted)
            returned.set(true)
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the start reached its pause before any child existed")
            awaitParked(closer)
            closer.interrupt()
            closer.join(5_000L)

            assertTrue(returned.get(), "the interrupted closing returned")
            assertTrue(
                statusRestored.get(),
                "the caller reads its own interruption in its status",
            )
            assertEquals(
                listOf(CleanupFailure("shutdown-wait", "InterruptedException")),
                supervisor.cleanupDiagnosis().retained,
                "the reservation the interrupted closing left behind was told as an interruption",
            )
        } finally {
            release.countDown()
        }
        starter.join(5_000L)

        assertFalse(starter.isAlive, "the revoked start returned instead of launching")
        val refused = assertInstanceOf(ServiceStartOutcome.Refused::class.java, outcome.get())
        assertEquals(
            "the-service-is-closing",
            (refused.refusal as ServiceRefusal.RunStartRefused).reason,
            "an interrupted closing does not reopen the admission",
        )
        assertEquals(
            0,
            synchronized(port.requests) { port.requests.size },
            "no child reached the port after the interrupted closing began",
        )
        assertEquals(
            0,
            supervisor.supervisedRunsInFlight(),
            "the revoked reservation gave its slot of the budget back",
        )
    }

    /**
     * The last child ends after the shutdown budget already ran out.
     *
     * The drain is told by that ending itself —exactly once, with no
     * further stop asked— and a stop asked afterwards does not tell it
     * again: the telling is the move to closed, and that move happens once.
     */
    @Test
    fun `the last child to end after the deadline tells the drain once, with no further stop`(
        @TempDir root: Path,
    ) {
        val release = CountDownLatch(1)
        val supervisor = blockedChildren(
            root,
            count = 1,
            release = release,
            interrupted = CountDownLatch(1),
            shutdownWaitMillis = 400L,
        )
        val drained = CountDownLatch(1)
        val tellings = AtomicInteger(0)
        supervisor.whenDrained {
            tellings.incrementAndGet()
            drained.countDown()
        }
        try {
            supervisor.close()

            assertTrue(
                supervisor.hasLiveSupervisedChildren(),
                "the child outlived the budget and is kept",
            )
            assertEquals(
                0,
                tellings.get(),
                "nothing was told while accepted work still lives",
            )
        } finally {
            release.countDown()
        }

        assertTrue(
            drained.await(5, TimeUnit.SECONDS),
            "the last child ending told the drain without another stop",
        )
        assertEquals(1, tellings.get(), "the drain was told exactly once")
        supervisor.close()
        assertEquals(
            1,
            tellings.get(),
            "a stop asked after the drain does not tell it again",
        )
        awaitNoRunInFlight(supervisor)
    }

    /** The request whose preparation pauses inside [BlockingResolver]. */
    private fun pausedRequest(): ServiceStartRequest = request(
        "build.kts",
        configurationProvider = ServiceProviderReference("cfg", listOf("region")),
    )

    /**
     * The supervisor of [root], with the [port] that launches the children.
     */
    private fun supervisor(
        root: Path,
        port: DurableTaskRuntime,
        maxSupervisedRuns: Int = 4,
        startDeadlineMillis: Long = 5_000L,
        registry: ServiceStartRegistry = registryAt(root),
        credentialSessions: CredentialProviderSessions? = null,
        brokers: RunBrokerFactory? = null,
        configurations: ConfigurationResolver? = null,
        closer: SupervisedRunCloser = RecordingCloser(),
        sharedArchive: String? = null,
        shutdownWaitMillis: Long = ServiceRunSupervisor.SHUTDOWN_WAIT_MILLIS,
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
        startChildThread: (Thread) -> Unit = { thread -> thread.start() },
    ): ServiceRunSupervisor {
        val scripts = Files.createDirectories(root.resolve("scripts"))
        Files.writeString(scripts.resolve("build.kts"), "print(1)")
        Files.writeString(scripts.resolve("other.kts"), "print(2)")
        return ServiceRunSupervisor(
            admission = ServiceStartAdmission(scripts, null),
            runPolicy = ServiceRunPolicy(
                eventStore = "/tmp/store.db",
                controlRoot = "/tmp/control",
                deadlineMillis = 60_000L,
                allowNetwork = false,
            ),
            command = ServiceCommand(
                javaBinary = "/usr/bin/java",
                classpath = "/tmp/classpath",
                mainClass = "dev.rubentxu.pipeline.v2.application.MainKt",
                sharedArchive = sharedArchive,
            ),
            port = port,
            registry = registry,
            limits = ServiceStartLimits(
                maxSupervisedRuns = maxSupervisedRuns,
                startDeadlineMillis = startDeadlineMillis,
            ),
            supervisionRoot = root.resolve("supervisions"),
            collaborators = ServiceCollaborators(
                brokers = brokers,
                configurations = configurations,
                credentialSessions = credentialSessions,
            ),
            closer = closer,
            shutdownWaitMillis = shutdownWaitMillis,
            monotonicMillis = monotonicMillis,
            startChildThread = startChildThread,
        )
    }

    /**
     * The broker factory of a service whose runs ask a connected controller, with no provider
     * behind it: the controller is the only source of a credential.
     */
    private fun connectedBrokers(root: Path, grants: Set<CredentialGrant> = emptySet()): RunBrokerFactory =
        RunBrokerFactory(root.resolve("brokers"), provider = null) { grants }

    /**
     * The record of the starts, in [root].
     */
    private fun registryAt(root: Path): ServiceStartRegistry {
        val reading = ServiceStartRegistry.read(root.resolve(ServiceStartRegistry.FILE_NAME))
        return assertInstanceOf(ServiceStartRegistryReading.Read::class.java, reading).registry
    }

    /**
     * Waits until no supervised run is alive, and says so if one is not.
     *
     * The budget gives its slot back in the thread of the child, and that
     * thread finishes on its own time: a test that wants to see the slot
     * come back has to WAIT for it, and cannot assume it is already there.
     */
    private fun awaitNoRunInFlight(supervisor: ServiceRunSupervisor) {
        assertTrue(
            supervisor.awaitNoSupervisedRunInFlight(),
            "the child ended and gave its slot of the budget back",
        )
    }

    /**
     * Waits until [thread] is parked inside the call it made: a waiter told that
     * its start is inside the supervisor is a waiter that cannot miss the owner's
     * answer, which is the interleaving the same-key row is about.
     */
    private fun awaitParked(thread: Thread) {
        var attempts = 0
        while (
            thread.state != Thread.State.WAITING &&
            thread.state != Thread.State.TIMED_WAITING &&
            attempts < MAX_PARK_SPINS
        ) {
            Thread.yield()
            attempts++
        }
    }

    /**
     * The request to start [script], of the client whose credential has the
     * digest [digest].
     */
    private fun request(
        script: String,
        key: String? = null,
        digest: String = DIGEST,
        credentialProvider: String? = null,
        parameters: Map<String, String> = emptyMap(),
        contract: List<ParameterSpec> = emptyList(),
        configurationProvider: ServiceProviderReference? = null,
    ): ServiceStartRequest = ServiceStartRequest(
        script = script,
        workspace = null,
        idempotencyKey = key,
        credentialDigest = digest,
        credentialProvider = credentialProvider,
        parameters = parameters,
        parameterContract = contract,
        configurationProvider = configurationProvider,
    )

    /**
     * The receipt the child of [request] printed: it carries the
     * correlation the child was given, as a real child does.
     */
    private fun receiptOf(request: TaskExecutionRequest): OutputChunk =
        receipt(RUN_ID, correlationOf(request), OWNER_ID)

    /**
     * The correlation the supervisor gave to the child of [request].
     */
    private fun correlationOf(request: TaskExecutionRequest): String {
        val argv = (request.task as TaskSpec.ExecTask).argv
        val index = argv.indexOf("--correlation-id")
        return argv[index + 1]
    }

    /**
     * The receipt of a launch that owns itself.
     */
    private fun receipt(runId: String, correlationId: String, ownerId: String): OutputChunk =
        OutputChunk.stdout(
            (
                """{"schema":"pipelinek.launch/1","runId":"$runId","correlationId":"$correlationId",""" +
                    """"ownerId":"$ownerId","startedAtMs":1700,"status":"Launched"}""" + "\n"
                ).toByteArray(),
        )

    /**
     * The receipt of a launch that was refused.
     */
    private fun refusedReceipt(reason: String): OutputChunk =
        OutputChunk.stdout(
            (
                """{"schema":"pipelinek.launch/1","runId":"","correlationId":"corr-1",""" +
                    """"ownerId":"","startedAtMs":1700,"status":"Refused:$reason"}""" + "\n"
                ).toByteArray(),
        )

    /**
     * The receipt of [request] as the producer's own encoder writes it.
     */
    private fun encodedReceiptOf(request: TaskExecutionRequest): OutputChunk =
        OutputChunk.stdout(
            LaunchReceipt.encode(
                LaunchReceipt.launched(
                    runId = RunId(RUN_ID),
                    correlationId = CorrelationId(correlationOf(request)),
                    ownerId = checkNotNull(RunOwnerId.of(OWNER_ID)),
                    startedAtMs = 1700L,
                    controlDir = null,
                ),
            ).toByteArray(),
        )

    /**
     * One raw receipt line with the given [status] and [startedAtMsJson], carrying
     * the correlation of [correlationId] and otherwise the shape the producer writes.
     */
    private fun launchLine(
        correlationId: String,
        status: String,
        startedAtMsJson: String = "1700",
    ): OutputChunk =
        OutputChunk.stdout(
            (
                """{"schema":"pipelinek.launch/1","runId":"$RUN_ID","correlationId":"$correlationId",""" +
                    """"ownerId":"$OWNER_ID","startedAtMs":$startedAtMsJson,"status":"$status"}""" + "\n"
                ).toByteArray(),
        )

    /**
     * A closer that keeps what it was asked to write, so a row can read the end
     * the supervisor chose.
     *
     * The closer is a DOOR of the supervisor, and this lane asks about the
     * supervisor: what it asks that door to write, and what it says in it. The
     * door that writes for real lives in the integration lane, against a real
     * store, and its own guarantees are not this lane's business.
     */
    private class RecordingCloser : SupervisedRunCloser {

        /** The ends the supervisor asked to be written, by the run they are about. */
        private val ends = ConcurrentHashMap<String, SupervisedRunEnd>()

        override fun closeWithoutTerminal(runId: String, end: SupervisedRunEnd): SupervisedRunClosure {
            ends[runId] = end
            return SupervisedRunClosure.Closed("event-of-the-lane")
        }

        /**
         * The end the supervisor asked to be written for [runId], or null when it
         * asked for none.
         */
        fun endOf(runId: String): SupervisedRunEnd? = ends[runId]
    }

    /**
     * A port that launches a child that behaves the way the test says.
     */
    private class FakePort(
        private val behaviour: suspend (TaskExecutionRequest, ExecutionOutputSink) -> Unit,
    ) : DurableTaskRuntime {

        /** The requests the supervisor asked for. */
        val requests = mutableListOf<TaskExecutionRequest>()

        override suspend fun execute(
            request: TaskExecutionRequest,
            outputSink: ExecutionOutputSink,
        ): TaskExecutionResult {
            synchronized(requests) { requests += request }
            behaviour(request, outputSink)
            return TaskExecutionResult(exitCode = 0, startedAtEpochMs = 0L, endedAtEpochMs = 0L)
        }
    }

    /**
     * A resolver that pauses the start inside its preparation until
     * [release] opens, then answers the one asked key: the start is in
     * flight, before any child thread exists.
     */
    private class BlockingResolver(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : ConfigurationResolver {
        override fun resolve(owner: String, provider: String, keys: List<String>): ProviderResolution {
            entered.countDown()
            release.await()
            val values = keys.associateWith { "3" }
            return ProviderResolution.Resolved(
                values,
                ProviderProvenance(
                    provider = provider,
                    revision = "rev-1",
                    digest = configurationDigest(values),
                    types = values.keys.associateWith { "integer" },
                ),
            )
        }
    }

    private companion object {
        /** The run the child minted for itself. */
        private const val RUN_ID: String = "run-minted-by-the-child"

        /** The authority that holds the run's lease. */
        private const val OWNER_ID: String = "owner-1"

        /** The digest of the credential of the client that asks. */
        private const val DIGEST: String = "digest-of-the-client"

        /** The digest of the credential of another client. */
        private const val OTHER_DIGEST: String = "digest-of-another-client"

        /** The correlation the service gives to a run. */
        private const val CORRELATION: String = "correlation-1"

        /** How long a thread may take to park before the row stops waiting for it. */
        private const val MAX_PARK_SPINS: Int = 1_000_000
    }
}
