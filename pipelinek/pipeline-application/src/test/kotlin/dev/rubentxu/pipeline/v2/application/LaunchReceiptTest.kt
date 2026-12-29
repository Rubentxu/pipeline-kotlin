package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.CorrelationId
import dev.rubentxu.pipeline.v2.domain.RunId
import dev.rubentxu.pipeline.v2.runtime.durable.RunOwnerId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * The reading of a receipt of a launch, against the shape the writing emits.
 *
 * ## The guarantee under trial
 *
 * That a line is believed as a launch only when it is a receipt the producer
 * writes: the status the producer writes, every field with the type the
 * producer writes, and identifiers that name something. A line that claims
 * the schema but breaks the shape is invalid evidence — never a launch —
 * and a line that is not about the launch at all is looked past.
 *
 * ## The capacity this serves
 *
 * The supervisor that starts runs from a child's output: it may complete a
 * reservation only on a receipt, and it must refuse on a receipt that does
 * not hold, without mistaking the run's own output for either.
 */
class LaunchReceiptTest {

    @Test
    fun `a launched receipt survives encoding and reading`() {
        val receipt = LaunchReceipt.launched(
            runId = RunId("run-1"),
            correlationId = CorrelationId("corr-1"),
            ownerId = checkNotNull(RunOwnerId.of("owner-1")),
            startedAtMs = 1700L,
            controlDir = Path.of("control"),
        )

        val decoded = LaunchReceipt.decode(LaunchReceipt.encode(receipt))

        assertEquals(LaunchReceiptDecode.Receipt(receipt), decoded)
    }

    @Test
    fun `a refused receipt survives encoding and reading`() {
        val receipt = LaunchReceipt.refused(
            correlationId = CorrelationId("corr-1"),
            reason = "the-script-does-not-compile",
            startedAtMs = 1700L,
        )

        val decoded = LaunchReceipt.decode(LaunchReceipt.encode(receipt))

        assertEquals(LaunchReceiptDecode.Receipt(receipt), decoded)
    }

    @Test
    fun `a receipt written before this reader existed still reads`() {
        // The shape the encoder has always written: no control directory,
        // refused with both identifiers empty.
        val launched = """{"schema":"pipelinek.launch/1","runId":"run-1","correlationId":"corr-1","ownerId":"owner-1","startedAtMs":1700,"status":"Launched"}"""
        val refused = """{"schema":"pipelinek.launch/1","runId":"","correlationId":"corr-1","ownerId":"","startedAtMs":1700,"status":"Refused:the-script-does-not-compile"}"""

        val launchedDecoded = assertInstanceOf(LaunchReceiptDecode.Receipt::class.java, LaunchReceipt.decode(launched))
        assertEquals(LaunchStatus.Launched, launchedDecoded.receipt.status)
        val refusedDecoded = assertInstanceOf(LaunchReceiptDecode.Receipt::class.java, LaunchReceipt.decode(refused))
        assertEquals(LaunchStatus.Refused("the-script-does-not-compile"), refusedDecoded.receipt.status)
    }

    @Test
    fun `output that is not about the launch is not a receipt`() {
        val lines = listOf(
            "the child is warming up",
            "",
            "[1,2,3]",
            """{"schema":"another/1","runId":"run-1","status":"Launched"}""",
            """{"runId":"run-1","correlationId":"corr-1","ownerId":"owner-1","startedAtMs":1700,"status":"Launched"}""",
        )

        for (line in lines) {
            assertEquals(
                LaunchReceiptDecode.NotAReceipt,
                LaunchReceipt.decode(line),
                "this line carries no launch receipt: $line",
            )
        }
    }

    @Test
    fun `a line that claims the schema but breaks the shape is invalid`() {
        val invalid = listOf(
            "an unknown status" to line(statusJson = "\"Running\""),
            "a bare refused with no reason" to line(statusJson = "\"Refused\""),
            "a refused whose reason says nothing" to line(statusJson = "\"Refused:\""),
            "a status of the wrong type" to line(statusJson = "7"),
            "a missing owner" to
                """{"schema":"pipelinek.launch/1","runId":"run-1","correlationId":"corr-1","startedAtMs":1700,"status":"Launched"}""",
            "a run id of the wrong type" to line(runIdJson = "42"),
            "a correlation of the wrong type" to line(correlationIdJson = "true"),
            "a start time written as a string" to line(startedAtMsJson = "\"1700\""),
            "a start time that is no whole number" to line(startedAtMsJson = "1.5"),
            "a blank run id on a launch" to line(runIdJson = "\"\""),
            "a blank correlation on a refusal" to line(
                correlationIdJson = "\"\"",
                runIdJson = "\"\"",
                ownerIdJson = "\"\"",
                statusJson = "\"Refused:nope\"",
            ),
            "a control directory of the wrong type" to line(controlDirJson = "42"),
        )

        for ((name, line) in invalid) {
            assertEquals(
                LaunchReceiptDecode.InvalidReceipt,
                LaunchReceipt.decode(line),
                name,
            )
        }
    }

    /**
     * The receipt line with the given JSON fragments, shaped as the producer writes it.
     */
    private fun line(
        runIdJson: String = "\"run-1\"",
        correlationIdJson: String = "\"corr-1\"",
        ownerIdJson: String = "\"owner-1\"",
        startedAtMsJson: String = "1700",
        controlDirJson: String? = null,
        statusJson: String = "\"Launched\"",
    ): String {
        val controlDir = controlDirJson?.let { ""","controlDir":$it""" }.orEmpty()
        return """{"schema":"pipelinek.launch/1","runId":$runIdJson,"correlationId":$correlationIdJson,"ownerId":$ownerIdJson,"startedAtMs":$startedAtMsJson$controlDir,"status":$statusJson}"""
    }
}
