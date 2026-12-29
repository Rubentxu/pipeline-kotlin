package dev.rubentxu.pipeline.v2.domain.durable

import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.domain.SecretHandle

/**
 * Which pipe a chunk came from.
*/
enum class TaskStream { STDOUT, STDERR }

/**
 * One bounded window of process output (spec invariant: memory O(chunk),
 * never O(total output)). Chunks are delivered to the
 * [ExecutionOutputSink] as the process produces them; nothing in the
 * runtime may buffer the whole stream.
 *
 * A chunk is an arbitrary byte window, and nothing more: a boundary may
 * fall at any byte, including inside a multi-byte UTF-8 sequence, and a
 * read may return fewer bytes than the window holds. A consumer that
 * assembles text must therefore assemble the BYTES first and decode a
 * complete unit; decoding chunk by chunk corrupts whatever a cut
 * separates.
*/
class OutputChunk(
    val stream: TaskStream,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is OutputChunk && other.stream == stream && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * stream.hashCode() + data.contentHashCode()

    override fun toString(): String = "OutputChunk(stream=$stream, bytes=${data.size})"

    /**
     * Builds a chunk for one of the two output streams.
     *
     * The factories exist so that a producer names the stream it read from
     * instead of repeating the stream constant at the call site.
     */
    companion object {
        fun stdout(data: ByteArray): OutputChunk = OutputChunk(TaskStream.STDOUT, data)
        fun stderr(data: ByteArray): OutputChunk = OutputChunk(TaskStream.STDERR, data)
    }
}

/**
 * Streaming destination for process output. Implementations MUST be
 * safe to call from two concurrent pump contexts (stdout and stderr are
 * drained concurrently per the spec).
 * Prohibited on the producing side: `readText()` / `readAllBytes()` over
 * unbounded pipes — only bounded chunks cross this interface.
*/
fun interface ExecutionOutputSink {
    suspend fun append(chunk: OutputChunk)
}

/**
 * Terminal state of one durable task execution.
 * Exactly one of the boolean flags is a "why it ended" marker:
 * [timedOut] (watchdog killed the process tree after [TaskExecutionRequest.timeoutMs]),
 * [cancelled] (external cancellation), or neither (the process exited on
 * its own with [exitCode]).
 * The booleans are public because the runtime writes them; consumers MUST NOT
 * read them directly. The single source of truth for "did this task succeed"
 * is [decideTaskTerminal] + [isSuccessFromDecision] in `TaskTerminalDecision.kt`,
 * which keeps the sealed ADT (`TaskTerminalDecision.Exited`/`TimedOut`/`Cancelled`)
 * as the only classification shape. Reading the booleans anywhere else is the defect this
 * paragraph exists to prevent, and NOTHING mechanically prevents it: a test that reads source
 * text to police this is forbidden by AGENTS.md section 2, so what holds the rule is the
 * routing, not a gate. A second reader would stay invisible until it disagreed with the
 * decider.
*/
data class TaskExecutionResult(
    val exitCode: Int,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
) {
    init {
        require(startedAtEpochMs <= endedAtEpochMs) {
            "TaskExecutionResult timestamps are inconsistent: started $startedAtEpochMs > ended $endedAtEpochMs"
        }
        require(!(timedOut && cancelled)) { "A result cannot be both timedOut and cancelled" }
    }
}

/**
 * Request to execute one durable task (port contract)
 * @property task the task to run.
 * @property runId identity of the pipeline invocation (chain)
 * @property opId durable journal key for the operation; the runtime
 *                 records its durable result under this id (atomic
 *                 result.txt-style write is an adapter concern).
 * @property attempt zero-based retry attempt (chain continuity)
 * @property timeoutMs wall-clock budget for the process; the watchdog
 *                     kills the whole process tree when it fires. `null`
 *                     means no deadline.
 * @property env typed environment (values are [SecretHandle]s so redaction
 *               precedes any persistence or transmission).
 * @property workspaceRoot process working directory; `null` lets the
 *                         adapter choose (its control dir).
*/
data class TaskExecutionRequest(
    val task: TaskSpec,
    val runId: RunId,
    val opId: String,
    val attempt: Int = 0,
    val timeoutMs: Long? = null,
    val env: Map<String, SecretHandle> = emptyMap(),
    val workspaceRoot: String? = null,
) {
    init {
        require(opId.isNotBlank()) { "TaskExecutionRequest.opId must not be blank" }
        require(attempt >= 0) { "TaskExecutionRequest.attempt must be non-negative" }
        require(timeoutMs == null || timeoutMs > 0) { "timeoutMs must be positive when present" }
    }
}

/**
 * Port for durable process execution — of GENERIC TASKS.
 *
 * ## What this port guarantees
 *
 * A [TaskSpec] executed durably: concurrent stdout/stderr drains, O(chunk) memory, a deadline or
 * a cancellation that fires WHILE the process lives, process-tree termination, an atomic durable
 * result and reconcile-after-restart. Those invariants hold in ONE place, and that place is this
 * port's adapter.
 *
 * ## What this port is NOT
 *
 * It is NOT the only place where this product creates a process. It used to say it was — this
 * KDoc claimed that "production may contain `ProcessBuilder` only inside this port's adapter" and
 * that every `sh`/`git`/`tar` execution had to migrate onto this seam — and that claim was false,
 * and worse than no claim at all: a reader designs against a limit the code does not have.
 *
 * There are FOUR places in the product that reach for a process, each with its own protocol, its
 * own guarantees and its own readers. Three of them CREATE one; the fourth only sends signals.
 * They live in `pipeline-step-sdk/runtime`, under
 * `dev.rubentxu.pipeline.v2.sdk.runtime.durable`:
 *
 *  - `task/ProcessDurableTaskRuntime` CREATES the generic task's child, and owns the invariants
 *    listed above.
 *  - `ShellProcessLauncher` CREATES the durable shell's wrapper child, and owns the argv that
 *    carries the wrapper and nothing else, the session the child leads, and the routing of the
 *    two output descriptors — a pure function of the composition.
 *  - `ProcessRendezvousHost` CREATES the rendezvous's FIFOs and the ingest agent's JVM, and owns
 *    the FIFO's type and permissions, the agent's detachment, and the readiness wait that keeps
 *    the child from blocking on a FIFO nobody reads.
 *  - `ShellWatchdog` CREATES none — it only sends `kill` signals — and owns the deadline's
 *    authority: the flag written BEFORE the kill, and the cookie scan that ends the whole
 *    session.
 *
 * ## Why they are not one thing
 *
 * They are four different contracts: a generic task, a durable shell, an auxiliary agent and a
 * signal. Even the two that end a child end it differently, on purpose: the generic task's child
 * is a direct child of this JVM, so its tree is the handle's descendants, while the durable
 * shell's child leads its own session, so its unit of termination is the session and the tree is
 * discovered by the operation cookie in the environment.
 *
 * The durable shell does NOT travel through this port, and this port does not claim it: the `sh`
 * step runs on the durable shell's own substrate on Linux, and on this port on the platforms where
 * that substrate cannot run. The two routes are different SUBSTRATES for different PLATFORMS, not
 * two choices for the same step.
 *
 * ## Contract
 * - Returns exactly one [TaskExecutionResult]; step failure is data
 *   (`exitCode`/`timedOut`/`cancelled`), never an exception. Throwing is
 *   reserved for invalid requests and runtime bugs (mirrors
 *   `StepDispatcher`).
 * - Output is delivered chunk-wise to the sink WHILE the process lives;
 *   the result is returned only after both pumps drain.
 * - Adapters must be fail-closed on restart: a request whose operation
 *   was interrupted mid-flight is reconciled, never silently trusted.
*/
interface DurableTaskRuntime {
    suspend fun execute(request: TaskExecutionRequest, outputSink: ExecutionOutputSink): TaskExecutionResult
}
