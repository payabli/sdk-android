package com.payabli.example.app.demo.flow

import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.terminal.TerminalAction
import com.payabli.example.app.demo.terminal.TerminalSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The same rules as the card-not-present sequence, over every state the session can be in.
 *
 * This screen has the most states, and the only step that can be skipped.
 */
class TerminalStepsTest {
    /** Readiness, session, activation refused, charge failed, which action is in flight, setup asked for again. */
    private data class Combination(
        val readiness: Readiness,
        val session: TerminalSessionState,
        val activationFailed: Boolean,
        val chargeFailed: Boolean,
        val working: TerminalAction?,
        val setupAskedAgain: Boolean,
    )

    private val everyState: List<Combination> =
        Readiness.entries.flatMap { readiness ->
            TerminalSessionState.entries.flatMap { session ->
                listOf(true, false).flatMap { activationFailed ->
                    listOf(true, false).flatMap { chargeFailed ->
                        (TerminalAction.entries + null).flatMap { working ->
                            listOf(true, false).map { setupAskedAgain ->
                                Combination(
                                    readiness,
                                    session,
                                    activationFailed,
                                    chargeFailed,
                                    working,
                                    setupAskedAgain,
                                )
                            }
                        }
                    }
                }
            }
        }

    private fun steps(c: Combination) =
        TerminalSteps.forCharging(
            c.readiness,
            c.session,
            c.activationFailed,
            c.chargeFailed,
            c.working,
            setupAskedAgain = c.setupAskedAgain,
        )

    @Test
    fun `no two steps ask for something at once, in any session state`() {
        everyState.forEach { combination ->
            val sequence = steps(combination)
            assertTrue(
                "$combination produced ${sequence.map { it.status }}",
                sequence.isWellFormed(),
            )
        }
    }

    @Test
    fun `a failure is never reported by more than one step`() {
        everyState.forEach { combination ->
            val failed = steps(combination).count { it.status == StepStatus.Failed }
            assertTrue("$combination reported $failed failures", failed <= 1)
        }
    }

    @Test
    fun `the sequence always has four steps and every one says what it is`() {
        everyState.forEach { combination ->
            val sequence = steps(combination)
            assertEquals(4, sequence.size)
            sequence.forEach {
                assertTrue("a step has no title", it.title.isNotBlank())
                assertTrue("${it.title} says nothing about the SDK", it.detail.isNotBlank())
            }
        }
    }

    // --- the order ---

    @Test
    fun `a device that cannot run Tap to Pay stops the sequence at the first step`() {
        val sequence = TerminalSteps.forCharging(Readiness.NotAvailable, TerminalSessionState.Idle, false)
        assertEquals(StepStatus.Failed, sequence[0].status)
        assertTrue("the reason went without the checks", sequence[0].status.showsContent)
        assertTrue("a later step asked for something", sequence.drop(1).none { it.status.isActionable })
    }

    @Test
    fun `a ready device hands the sequence to turning the terminal on`() {
        val sequence = TerminalSteps.forCharging(Readiness.Ready, TerminalSessionState.Idle, false)
        assertEquals(StepStatus.Done, sequence[0].status)
        assertEquals(StepStatus.Current, sequence[1].status)
    }

    @Test
    fun `starting the terminal is the app waiting, not the reader`() {
        listOf(
            TerminalSessionState.AttestingDevice,
            TerminalSessionState.FetchingConfig,
            TerminalSessionState.InitializingReader,
            TerminalSessionState.Reinitializing,
        ).forEach { session ->
            val sequence = TerminalSteps.forCharging(Readiness.Ready, session, false)
            assertEquals(session.toString(), StepStatus.InProgress, sequence[1].status)
            assertTrue("$session asked for something while working", !sequence[1].status.isActionable)
        }
    }

    @Test
    fun `a session that stopped keeps the step that can start it again`() {
        listOf(TerminalSessionState.Error, TerminalSessionState.SessionExpired).forEach { session ->
            val sequence = TerminalSteps.forCharging(Readiness.Ready, session, false)
            assertEquals(session.toString(), StepStatus.Failed, sequence[1].status)
            assertTrue("$session hid its retry", sequence[1].status.showsContent)
        }
    }

    @Test
    fun `a device awaiting registration is asked for a code, and cannot charge yet`() {
        val sequence = TerminalSteps.forCharging(Readiness.Ready, TerminalSessionState.PendingActivation, false)
        assertEquals("turning it on got as far as it can", StepStatus.Done, sequence[1].status)
        assertEquals(StepStatus.Current, sequence[2].status)
        assertEquals(StepStatus.Blocked, sequence[3].status)
    }

    @Test
    fun `a device waiting for a code is asked for one, whatever an earlier activation did`() {
        val asked =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.PendingActivation,
                activationFailed = false,
                activated = true,
            )
        assertEquals(StepStatus.Current, asked[2].status)
        val refused =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.PendingActivation,
                activationFailed = true,
                activated = true,
            )
        assertEquals(StepStatus.Failed, refused[2].status)
    }

    @Test
    fun `a refused activation keeps its own step and blocks the charge`() {
        val sequence = TerminalSteps.forCharging(Readiness.Ready, TerminalSessionState.PendingActivation, true)
        assertEquals(StepStatus.Failed, sequence[2].status)
        assertTrue("the code field went with the failure", sequence[2].status.showsContent)
        assertEquals(StepStatus.Blocked, sequence[3].status)
    }

    @Test
    fun `an activation refused because the device is not waiting for one sends the sequence back to setup`() {
        val sequence =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.PendingActivation,
                activationFailed = true,
                setupAskedAgain = true,
            )
        assertEquals(StepStatus.Failed, sequence[1].status)
        assertTrue("the setup button went with the failure", sequence[1].status.showsContent)
        assertEquals(StepStatus.Blocked, sequence[2].status)
        assertEquals(StepStatus.Blocked, sequence[3].status)
    }

    @Test
    fun `a device the reader vendor denied fails at the payment, not back at setup`() {
        // Attestation, configuration and activation all succeeded; the vendor then refused the handset.
        val sequence =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.Error,
                activationFailed = false,
                activated = true,
                readerDenied = true,
            )
        assertEquals("setup did everything it owns", StepStatus.Done, sequence[1].status)
        assertEquals(StepStatus.Done, sequence[2].status)
        assertEquals("the refusal belongs where it bites", StepStatus.Failed, sequence[3].status)
    }

    @Test
    fun `a session waiting for a code again asks for one after an earlier activation`() {
        val again =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.PendingActivation,
                activationFailed = false,
                activated = true,
            )
        assertEquals(StepStatus.Current, again[2].status)
    }

    @Test
    fun `an activation that succeeded reads as done, not as one that never applied`() {
        // Both let step 4 run, and they say different things happened. The session reports Ready for
        // either, so only the caller can tell them apart.
        val activated =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.Ready,
                activationFailed = false,
                activated = true,
            )
        assertEquals(StepStatus.Done, activated[2].status)
        assertEquals(StepStatus.Current, activated[3].status)
    }

    @Test
    fun `a terminal that never needed activation says so rather than pretending it is done`() {
        val sequence = TerminalSteps.forCharging(Readiness.Ready, TerminalSessionState.Ready, false)
        assertEquals(StepStatus.NotNeeded, sequence[2].status)
        assertEquals(StepStatus.Current, sequence[3].status)
    }

    @Test
    fun `a charge under way is the charge step in progress, with the steps before it finished`() {
        listOf(
            TerminalSessionState.OpeningPayment,
            TerminalSessionState.WaitingForCard,
            TerminalSessionState.ClosingPayment,
        ).forEach { session ->
            val sequence = TerminalSteps.forCharging(Readiness.Ready, session, false, false, TerminalAction.Charge)
            assertEquals(session.toString(), StepStatus.Done, sequence[1].status)
            assertEquals(session.toString(), StepStatus.NotNeeded, sequence[2].status)
            assertEquals(session.toString(), StepStatus.InProgress, sequence[3].status)
        }
    }

    @Test
    fun `an action in flight is the app working, not the reader`() {
        // A charge is in flight before its first stage is published, and the session reports
        // PendingActivation throughout an activation, so neither step can tell from it alone.
        val charging =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.Ready,
                false,
                false,
                TerminalAction.Charge,
            )
        assertEquals(StepStatus.InProgress, charging[3].status)
        assertTrue("a running charge asked for something", !charging[3].status.isActionable)

        val activating =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.PendingActivation,
                false,
                false,
                TerminalAction.Activate,
            )
        assertEquals(StepStatus.InProgress, activating[2].status)
    }

    @Test
    fun `a failed charge is reported by the step that took it`() {
        val sequence = TerminalSteps.forCharging(Readiness.Ready, TerminalSessionState.Ready, false, true, null)
        assertEquals(StepStatus.Failed, sequence[3].status)
        assertTrue("the retry went with the reason", sequence[3].status.showsContent)
    }

    @Test
    fun `a captured payment finishes the step that took it`() {
        // The session reports Ready before and after a charge, so without the recorded outcome this
        // step reads Current and a merchant who has just been paid is told to take a payment.
        val sequence =
            TerminalSteps.forCharging(
                readiness = Readiness.Ready,
                session = TerminalSessionState.Ready,
                activationFailed = false,
                charged = true,
            )
        assertEquals(StepStatus.Done, sequence[3].status)
    }

    @Test
    fun `a charge that failed after one that worked reports the failure`() {
        // Both recorded, because a merchant acts on the attempt they just made rather than the best
        // one of the session.
        val sequence =
            TerminalSteps.forCharging(
                readiness = Readiness.Ready,
                session = TerminalSessionState.Ready,
                activationFailed = false,
                chargeFailed = true,
                charged = true,
            )
        assertEquals(StepStatus.Failed, sequence[3].status)
    }

    @Test
    fun `a step that is working keeps what its controls are holding`() {
        // Hiding them disposes the composition, and the amount typed in goes with it.
        val charging =
            TerminalSteps.forCharging(
                Readiness.Ready,
                TerminalSessionState.Ready,
                false,
                false,
                TerminalAction.Charge,
            )
        assertTrue("the amount went off screen mid-charge", charging[3].status.showsContent)
    }

    @Test
    fun `every step a reader can act on shows its controls`() {
        everyState.forEach { combination ->
            steps(combination).filter { it.status.isActionable }.forEach { step ->
                assertTrue("${step.status} asks for something it does not show", step.status.showsContent)
            }
        }
    }

    @Test
    fun `starting the terminal holds the steps after it`() {
        // The session reaches Ready before initialize() returns. Reading it alone marked step 2 done
        // and handed the sequence to step 4, both while the work that got there was still running.
        listOf(TerminalAction.Initialize, TerminalAction.Reinitialize).forEach { action ->
            val sequence =
                TerminalSteps.forCharging(Readiness.Ready, TerminalSessionState.Ready, false, false, action)
            assertEquals(action.toString(), StepStatus.InProgress, sequence[1].status)
            assertEquals("$action handed on early", StepStatus.Blocked, sequence[2].status)
            assertEquals("$action handed on early", StepStatus.Blocked, sequence[3].status)
        }
    }

    @Test
    fun `only the step an action belongs to reports it`() {
        everyState.filter { it.working in stepActions }.forEach { combination ->
            val working = steps(combination).withIndex().filter { it.value.status == StepStatus.InProgress }
            working.forEach { (index, _) ->
                val expected =
                    when (index) {
                        2 -> TerminalAction.Activate
                        3 -> TerminalAction.Charge
                        // Step 2 reads the session, which reports its own progress.
                        else -> null
                    }
                if (expected != null) {
                    assertEquals("$combination", expected, combination.working)
                }
            }
        }
    }

    @Test
    fun `an action in flight belongs to one step, and holds every step after it`() {
        // The rule the screen rests on, and the one three separate defects broke: each call
        // publishes its final state and stays suspended after it, so a step reading the session
        // before the action in flight finishes early and hands on over work still running.
        val owner =
            mapOf(
                TerminalAction.Initialize to 1,
                TerminalAction.Reinitialize to 1,
                TerminalAction.Activate to 2,
                TerminalAction.Charge to 3,
            )
        everyState.filter { it.working in stepActions }.forEach { combination ->
            val sequence = steps(combination)
            val index = owner.getValue(combination.working!!)
            val step = sequence[index]

            // Blocked when something earlier is unfinished; otherwise it is the step working.
            assertTrue(
                "$combination left ${combination.working} reported by ${step.status}",
                step.status == StepStatus.InProgress || step.status == StepStatus.Blocked,
            )
            sequence.drop(index + 1).forEach {
                assertEquals("$combination handed on over a running action", StepStatus.Blocked, it.status)
            }
        }
    }

    @Test
    fun `a close in flight belongs to no step, so it moves none`() {
        everyState.filter { it.working == TerminalAction.Close }.forEach { combination ->
            assertEquals(
                "$combination",
                steps(combination.copy(working = null)).map { it.status },
                steps(combination).map { it.status },
            )
        }
    }

    /** The actions a step runs. A close runs whatever the session's state, so it is not one. */
    private val stepActions = TerminalAction.entries - TerminalAction.Close

    @Test
    fun `charging is only ever offered by a ready terminal`() {
        everyState.forEach { combination ->
            val charge = steps(combination)[3]
            if (charge.status.isActionable) {
                assertEquals(
                    "$combination offered a charge",
                    TerminalSessionState.Ready,
                    combination.session,
                )
            }
        }
    }
}
