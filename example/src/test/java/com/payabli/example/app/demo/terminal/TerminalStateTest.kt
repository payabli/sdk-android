package com.payabli.example.app.demo.terminal

import com.payabli.example.app.demo.flow.StepStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalStateTest {
    // --- the chip ---

    @Test
    fun `every state has a label and a tone`() {
        TerminalSessionState.entries.forEach { state ->
            val spec = chipSpecFor(state)
            assertTrue("$state has no label", spec.label.isNotBlank())
        }
    }

    @Test
    fun `ready is the only state that reads as ready`() {
        TerminalSessionState.entries.forEach { state ->
            val expected = if (state == TerminalSessionState.Ready) ChipTone.Ready else null
            if (expected != null) {
                assertEquals(expected, chipSpecFor(state).tone)
            } else {
                assertNotEquals("$state should not read as ready", ChipTone.Ready, chipSpecFor(state).tone)
            }
        }
    }

    @Test
    fun `only expiry and error raise an alert`() {
        val alerting =
            TerminalSessionState.entries.filter { chipSpecFor(it).tone == ChipTone.Alert }
        assertEquals(
            listOf(TerminalSessionState.SessionExpired, TerminalSessionState.Error),
            alerting,
        )
    }

    @Test
    fun `pending activation is not an alert, because nothing is broken`() {
        assertEquals(ChipTone.Pending, chipSpecFor(TerminalSessionState.PendingActivation).tone)
    }

    @Test
    fun `no two states share a label`() {
        val labels = TerminalSessionState.entries.map { chipSpecFor(it).label }
        assertEquals(labels.size, labels.toSet().size)
    }

    // --- outcome wording ---

    @Test
    fun `a success sits under its own step, so it names no step`() {
        assertEquals("✓ Reader ready", TerminalActionOutcome.success(TerminalAction.Initialize))
        assertEquals("✓ Reader ready", TerminalActionOutcome.success(TerminalAction.Reinitialize))
        assertEquals("✓ Device activated", TerminalActionOutcome.success(TerminalAction.Activate))
    }

    @Test
    fun `a charge's success names the transaction it took`() {
        assertEquals(
            "✓ Charged · txn demo-txn-0001",
            TerminalActionOutcome.success(TerminalAction.Charge, "demo-txn-0001"),
        )
    }

    // --- the line under a step ---

    @Test
    fun `a step shows its own action's line`() {
        listOf(StepStatus.Current, StepStatus.InProgress, StepStatus.Failed).forEach { status ->
            assertEquals(
                "$status",
                "✗ The card was declined.",
                TerminalActionOutcome.stepLine(status, "✗ The card was declined.") { "The session expired." },
            )
        }
        assertEquals(
            "✓ Reader ready",
            TerminalActionOutcome.stepLine(StepStatus.Done, "✓ Reader ready") { "The session expired." },
        )
    }

    @Test
    fun `a finished step drops a failure line, which belongs to the step that cannot happen`() {
        // The reader refusal: every call the setup step makes succeeds, so it reads done, and its line is the ✗.
        assertEquals("", TerminalActionOutcome.stepLine(StepStatus.Done, "✗ This device cannot take payments.") { "" })
    }

    @Test
    fun `a success line shows only while what it claims still holds`() {
        listOf(StepStatus.Done, StepStatus.Current, StepStatus.InProgress).forEach { status ->
            assertEquals(
                "$status",
                "",
                TerminalActionOutcome.stepLine(status, "✓ Reader ready", holds = false) { "The session expired." },
            )
        }
        // A failure line does not claim the state, so it shows whatever holds.
        assertEquals(
            "✗ The card was declined.",
            TerminalActionOutcome.stepLine(StepStatus.Current, "✗ The card was declined.", holds = false) { "" },
        )
    }

    @Test
    fun `a blocked or skipped step shows no line`() {
        listOf(StepStatus.Blocked, StepStatus.NotNeeded).forEach { status ->
            listOf("✓ Reader ready", "✗ The card was declined.").forEach { own ->
                assertEquals("$status $own", "", TerminalActionOutcome.stepLine(status, own) { "The session expired." })
            }
        }
    }

    @Test
    fun `a step the session failed, with no failure line of its own, shows the session's reason`() {
        assertEquals(
            "The session expired.",
            TerminalActionOutcome.stepLine(StepStatus.Failed, "") { "The session expired." },
        )
        assertEquals(
            "The session expired.",
            TerminalActionOutcome.stepLine(StepStatus.Failed, "✓ Reader ready") { "The session expired." },
        )
    }

    @Test
    fun `a step that has not failed does not borrow the session's reason`() {
        assertEquals("", TerminalActionOutcome.stepLine(StepStatus.Current, "") { "The session expired." })
    }

    @Test
    fun `a failure carries the error's own message and names no step`() {
        assertEquals(
            "✗ Enter an amount greater than zero",
            TerminalActionOutcome.failure(
                IllegalArgumentException("Enter an amount greater than zero"),
            ),
        )
    }

    @Test
    fun `a terminal failure shows its screen line, not its message`() {
        assertEquals(
            "✗ The card was declined. (3020)",
            TerminalActionOutcome.failure(
                TerminalFailure("The card was declined. (3020)", RuntimeException("CARD_DECLINED")),
            ),
        )
    }

    @Test
    fun `a failure with no message falls back to the exception type`() {
        assertEquals(
            "✗ IllegalStateException",
            TerminalActionOutcome.failure(
                IllegalStateException(),
            ),
        )
    }

    @Test
    fun `only a stopped session has a reason to report`() {
        val withReason = TerminalSessionState.entries.filter { sessionFailureReason(it).isNotEmpty() }
        assertEquals(
            listOf(TerminalSessionState.SessionExpired, TerminalSessionState.Error).sorted(),
            withReason.sorted(),
        )
    }

    @Test
    fun `a stopped session reports the reason the SDK named`() {
        // Without this the step says only that the session stopped, which is the same sentence whether a
        // paypoint needs changing, a service is down, or the device can never do this at all. The
        // ineligible reason has no line of its own, so the tests under its own name carry that one.
        TerminalFailureReason.entries
            .filterNot { it == TerminalFailureReason.DeviceIneligible }
            .forEach { reason ->
                assertEquals(
                    reason.message,
                    sessionFailureReason(TerminalSessionState.Error, reason),
                )
            }
    }

    @Test
    fun `an ineligible device shows the line for the error that was thrown`() {
        // Four error codes land the ineligible reason and a line fixed to the reason cannot say
        // which, so the line chosen for the error's type is shown.
        val refused = "This device isn't set up for Tap to Pay. Contact Payabli support with the device ID."
        val osTooOld = "This phone's Android version is too old for Tap to Pay."

        assertEquals(
            refused,
            sessionFailureReason(
                TerminalSessionState.Error,
                TerminalFailureReason.DeviceIneligible,
                deviceLine = refused,
            ),
        )
        assertEquals(
            osTooOld,
            sessionFailureReason(
                TerminalSessionState.Error,
                TerminalFailureReason.DeviceIneligible,
                deviceLine = osTooOld,
            ),
        )
    }

    @Test
    fun `an ineligible device with no captured message claims no cause`() {
        // The same words as a failure that named no reason: both say nothing more is known. The
        // second pin keeps the two hand-written copies of the sentence together.
        assertEquals(
            "The session stopped.",
            sessionFailureReason(TerminalSessionState.Error, TerminalFailureReason.DeviceIneligible),
        )
        assertEquals(
            TerminalFailureReason.DeviceIneligible.message,
            sessionFailureReason(TerminalSessionState.Error, null),
        )
    }

    @Test
    fun `the ineligible landing outranks an earlier charge's outcome`() {
        // A charge failure an earlier attempt left is not the current failure: the ineligible
        // landing is, so its line is the charge step's.
        val refused = "This device isn't set up for Tap to Pay. Contact Payabli support with the device ID."

        assertEquals(
            refused,
            chargeStepFailure(
                "✗ The card was declined. (3020)",
                TerminalSessionState.Error,
                TerminalFailureReason.DeviceIneligible,
                deviceLine = refused,
            ),
        )
    }

    @Test
    fun `a charge that may have taken money keeps its warning beside the ineligible landing's line`() {
        val refused = "This device isn't set up for Tap to Pay. Contact Payabli support with the device ID."
        val warning = "This payment may have gone through. Check before charging again."

        assertEquals(
            "$warning\n$refused",
            chargeStepFailure(
                warning,
                TerminalSessionState.Error,
                TerminalFailureReason.DeviceIneligible,
                deviceLine = refused,
                chargeWarns = true,
            ),
        )
    }

    @Test
    fun `a charge's own outcome is the line when no ineligible landing stands`() {
        assertEquals(
            "✗ The card was declined. (3020)",
            chargeStepFailure(
                "✗ The card was declined. (3020)",
                TerminalSessionState.Ready,
                null,
            ),
        )
    }

    @Test
    fun `a stopped session with no reason still says something`() {
        assertEquals("The session stopped.", sessionFailureReason(TerminalSessionState.Error, null))
    }

    @Test
    fun `every state the sequence marks failed can say why`() {
        // The step derivation and this reason read the same states. A state added to one and not the
        // other leaves a failed step with a blank reason and its retry unexplained.
        TerminalSessionState.entries
            .filter { chipSpecFor(it).tone == ChipTone.Alert }
            .forEach { assertTrue("$it has no reason", sessionFailureReason(it).isNotEmpty()) }
    }

    @Test
    fun `from picks the right half of the mapping`() {
        assertEquals(
            "✓ Reader ready",
            TerminalActionOutcome.from(TerminalAction.Reinitialize, Result.success("")),
        )
        assertEquals(
            "✗ nope",
            TerminalActionOutcome.from(TerminalAction.Reinitialize, Result.failure(IllegalStateException("nope"))),
        )
    }
}
