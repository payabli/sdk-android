package com.payabli.example.app.demo.flow

import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.terminal.TerminalSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the screen offers to run the full setup again, and what it says when it does. */
class TerminalRecoveryTest {
    @Test
    fun `an expired session offers recovery`() {
        assertEquals(
            TerminalRecovery.SessionExpired,
            TerminalSteps.recovery(Readiness.Ready, TerminalSessionState.SessionExpired),
        )
    }

    @Test
    fun `an errored session offers recovery`() {
        assertEquals(
            TerminalRecovery.SessionErrored,
            TerminalSteps.recovery(Readiness.Ready, TerminalSessionState.Error),
        )
    }

    @Test
    fun `nothing is offered while the device check is not done`() {
        listOf(Readiness.ActionNeeded, Readiness.NotAvailable).forEach { readiness ->
            assertNull("$readiness", TerminalSteps.recovery(readiness, TerminalSessionState.SessionExpired))
            assertNull("$readiness", TerminalSteps.recovery(readiness, TerminalSessionState.Error))
        }
    }

    @Test
    fun `a session that has not stopped offers none`() {
        TerminalSessionState.entries
            .filterNot { it == TerminalSessionState.SessionExpired || it == TerminalSessionState.Error }
            .forEach { session -> assertNull("$session", TerminalSteps.recovery(Readiness.Ready, session)) }
    }

    @Test
    fun `each cause says what the full setup does about it`() {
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
