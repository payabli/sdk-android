package com.payabli.example.app.demo.flow

import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the screen offers to run the full setup again, and what it says when it does. */
class TerminalRecoveryTest {
    /** The reasons a setup cannot repair: the phone, the configuration or the SDK has to change. */
    private val refused =
        listOf(
            TerminalFailureReason.DeviceIneligible,
            TerminalFailureReason.ConfigurationRejected,
            TerminalFailureReason.SdkInternalError,
        )

    private val errored =
        listOf(
            TerminalFailureReason.DeviceSetupRequired,
            TerminalFailureReason.ServiceUnavailable,
            TerminalFailureReason.ContactlessDisabled,
            TerminalFailureReason.DeviceKeyUnavailable,
            TerminalFailureReason.SessionEnded,
        )

    @Test
    fun `every failure reason is either refused or errored`() {
        assertEquals(TerminalFailureReason.entries.toSet(), (refused + errored).toSet())
        assertEquals(TerminalFailureReason.entries.size, refused.size + errored.size)
    }

    @Test
    fun `an expired session offers recovery`() {
        assertEquals(
            TerminalRecovery.SessionExpired,
            TerminalSteps.recovery(Readiness.Ready, TerminalSessionState.SessionExpired, failureReason = null),
        )
    }

    @Test
    fun `a session errored for a reason a setup can repair offers recovery`() {
        (errored + null).forEach { reason ->
            assertEquals(
                "$reason",
                TerminalRecovery.SessionErrored,
                TerminalSteps.recovery(Readiness.Ready, TerminalSessionState.Error, reason),
            )
        }
    }

    @Test
    fun `a session refused for a reason no setup repairs offers none`() {
        refused.forEach { reason ->
            assertNull("$reason", TerminalSteps.recovery(Readiness.Ready, TerminalSessionState.Error, reason))
        }
    }

    @Test
    fun `nothing is offered while the device check is not done`() {
        listOf(Readiness.ActionNeeded, Readiness.NotAvailable).forEach { readiness ->
            assertNull(TerminalSteps.recovery(readiness, TerminalSessionState.SessionExpired, failureReason = null))
            errored.forEach { reason ->
                assertNull("$readiness $reason", TerminalSteps.recovery(readiness, TerminalSessionState.Error, reason))
            }
        }
    }

    @Test
    fun `a session that has not stopped offers none`() {
        TerminalSessionState.entries
            .filterNot { it == TerminalSessionState.SessionExpired || it == TerminalSessionState.Error }
            .forEach { session ->
                (TerminalFailureReason.entries + null).forEach { reason ->
                    assertNull("$session $reason", TerminalSteps.recovery(Readiness.Ready, session, reason))
                }
            }
    }

    @Test
    fun `each cause says what the full setup does about it, in the iOS sample's words`() {
        assertEquals(
            "The session expired. This runs the full setup, attesting again only if the attested identity is gone.",
            TerminalRecovery.SessionExpired.line,
        )
        assertEquals(
            "The session errored. This runs the full setup, re-using the attested identity when it is still " +
                "held and attesting again when it is not.",
            TerminalRecovery.SessionErrored.line,
        )
    }
}
