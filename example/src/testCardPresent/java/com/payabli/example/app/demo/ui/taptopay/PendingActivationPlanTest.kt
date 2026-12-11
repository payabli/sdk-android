package com.payabli.example.app.demo.ui.taptopay

import com.payabli.example.app.demo.ui.taptopay.PendingActivationPlan.Step
import com.payabli.example.app.demo.ui.taptopay.PendingActivationPlan.Trigger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which path the Tap to Pay screen takes for a pending activation, and when it takes it again. */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingActivationPlanTest {
    private val plan = PendingActivationPlan()

    private fun step(
        activationId: String?,
        automatic: Boolean,
        trigger: Trigger = Trigger.SessionChanged,
    ): Step? = plan.step(pendingActivationId = activationId, activatesAutomatically = automatic, trigger = trigger)

    @Test
    fun `nothing runs while no activation is pending`() {
        assertNull(step(null, automatic = true))
        assertNull(step(null, automatic = false))
    }

    @Test
    fun `the switch on activates automatically`() {
        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true))
    }

    @Test
    fun `the switch off reports the id`() {
        assertEquals(Step.ReportActivationId("id-1"), step("id-1", automatic = false))
    }

    @Test
    fun `the automatic path runs once per id whatever triggers it`() {
        step("id-1", automatic = true)

        for (trigger in Trigger.entries) {
            assertNull("$trigger", step("id-1", automatic = true, trigger))
        }
    }

    @Test
    fun `a successful report is not sent again`() {
        step("id-1", automatic = false)

        for (trigger in Trigger.entries) {
            assertNull("$trigger", step("id-1", automatic = false, trigger))
        }
    }

    @Test
    fun `a new id is acted on`() {
        step("id-1", automatic = true)

        assertEquals(Step.ActivateAutomatically("id-2"), step("id-2", automatic = true))
    }

    @Test
    fun `a failed report is not sent again when the failing work ends`() {
        step("id-1", automatic = false)
        plan.reportFailed("id-1")

        assertNull(step("id-1", automatic = false, Trigger.WorkEnded))
    }

    @Test
    fun `a failed report is sent again on the next trigger, and then only once`() {
        step("id-1", automatic = false)
        plan.reportFailed("id-1")

        assertEquals(Step.ReportActivationId("id-1"), step("id-1", automatic = false, Trigger.CodeRequested))
        assertNull(step("id-1", automatic = false, Trigger.Appeared))
    }

    @Test
    fun `a failed report for an older id is not sent again`() {
        step("id-1", automatic = false)
        plan.reportFailed("id-1")
        step("id-2", automatic = false)

        assertNull(step("id-2", automatic = false, Trigger.Appeared))
    }

    @Test
    fun `an interrupted step runs again on the next trigger other than work ending, and then only once`() {
        (Trigger.entries - Trigger.WorkEnded).forEach { trigger ->
            listOf(true, false).forEach { automatic ->
                val fresh = PendingActivationPlan()
                val step = fresh.step("id-1", automatic, Trigger.SessionChanged)!!
                fresh.awaitingAnswer(step)

                assertNull("$trigger, work ending", fresh.step("id-1", automatic, Trigger.WorkEnded))
                assertEquals("$trigger", step, fresh.step("id-1", automatic, trigger))
                assertNull("$trigger", fresh.step("id-1", automatic, Trigger.Appeared))
            }
        }
    }

    @Test
    fun `an interrupted step in one mode does not run the other again`() {
        step("id-1", automatic = true)

        plan.awaitingAnswer(Step.ReportActivationId("id-1"))

        assertNull(step("id-1", automatic = true, Trigger.Appeared))
    }

    @Test
    fun `an interrupted step for another id does not run this one again`() {
        step("id-2", automatic = true)

        plan.awaitingAnswer(Step.ActivateAutomatically("id-1"))

        assertNull(step("id-2", automatic = true, Trigger.Appeared))
    }

    @Test
    fun `no step runs for an id sent back to setup, until setup is answered`() {
        step("id-1", automatic = false)
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
        plan.awaitingAnswer(Step.ActivateAutomatically("id-1"))
        plan.reportFailed("id-1")

        Trigger.entries.forEach { trigger ->
            assertNull("$trigger", step("id-1", automatic = true, trigger))
            assertNull("$trigger", step("id-1", automatic = false, trigger))
        }
        assertTrue(plan.waitsForSetup("id-1"))

        plan.setupAnswered(setUp = true)

        assertFalse(plan.waitsForSetup("id-1"))
        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true, Trigger.SwitchChanged))
    }

    @Test
    fun `an id sent back to setup does not stop another`() {
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")

        assertFalse(plan.waitsForSetup("id-2"))
        assertEquals(Step.ActivateAutomatically("id-2"), step("id-2", automatic = true))
    }

    @Test
    fun `turning the switch off reports the same id`() {
        step("id-1", automatic = true)

        assertEquals(Step.ReportActivationId("id-1"), step("id-1", automatic = false, Trigger.SwitchChanged))
    }

    @Test
    fun `turning the switch on activates the same id once`() {
        step("id-1", automatic = false)

        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true, Trigger.SwitchChanged))
        assertNull(step("id-1", automatic = true, Trigger.WorkEnded))
    }

    @Test
    fun `the switch turned off during the fetch stops the automatic step, and the manual one runs`() {
        val automatic = Step.ActivateAutomatically("id-1")
        assertEquals(automatic, step("id-1", automatic = true))

        assertFalse(
            PendingActivationPlan.isCurrent(automatic, pendingActivationId = "id-1", activatesAutomatically = false),
        )
        assertEquals(Step.ReportActivationId("id-1"), step("id-1", automatic = false, Trigger.WorkEnded))
    }

    @Test
    fun `a step is current only for the same pending id and mode`() {
        val automatic = Step.ActivateAutomatically("id-1")
        val report = Step.ReportActivationId("id-1")

        assertTrue(
            PendingActivationPlan.isCurrent(automatic, pendingActivationId = "id-1", activatesAutomatically = true),
        )
        assertFalse(
            PendingActivationPlan.isCurrent(automatic, pendingActivationId = "id-2", activatesAutomatically = true),
        )
        assertFalse(
            PendingActivationPlan.isCurrent(automatic, pendingActivationId = null, activatesAutomatically = true),
        )
        assertTrue(
            PendingActivationPlan.isCurrent(report, pendingActivationId = "id-1", activatesAutomatically = false),
        )
        assertFalse(
            PendingActivationPlan.isCurrent(report, pendingActivationId = "id-1", activatesAutomatically = true),
        )
    }

    @Test
    fun `only a refused code on a still pending session asks for another`() {
        assertTrue(PendingActivationPlan.asksForAnotherCode(asksForSetup = false, pendingActivationId = "id-1"))
        assertFalse(PendingActivationPlan.asksForAnotherCode(asksForSetup = false, pendingActivationId = null))
        assertFalse(PendingActivationPlan.asksForAnotherCode(asksForSetup = true, pendingActivationId = "id-1"))
        assertFalse(PendingActivationPlan.asksForAnotherCode(asksForSetup = true, pendingActivationId = null))
    }

    @Test
    fun `an answer is taken only by an open sheet still waiting for that id`() {
        assertTrue(PendingActivationPlan.sheetTakesAnswer("id-1", sheetIsOpen = true, pendingActivationId = "id-1"))
        assertFalse(PendingActivationPlan.sheetTakesAnswer("id-1", sheetIsOpen = false, pendingActivationId = "id-1"))
        assertFalse(PendingActivationPlan.sheetTakesAnswer("id-1", sheetIsOpen = true, pendingActivationId = "id-2"))
        assertFalse(PendingActivationPlan.sheetTakesAnswer("id-1", sheetIsOpen = true, pendingActivationId = null))
    }

    @Test
    fun `an id is handled once a step has run for it`() {
        assertFalse(plan.hasHandled("id-1"))
        step("id-1", automatic = true)

        assertTrue(plan.hasHandled("id-1"))
        assertFalse(plan.hasHandled("id-2"))
    }

    @Test
    fun `a step's description never carries the activation id`() {
        for (step in listOf(Step.ActivateAutomatically("id-0001"), Step.ReportActivationId("id-0001"))) {
            assertFalse(step.toString(), step.toString().contains("id-0001"))
        }
    }

    @Test
    fun `no trigger fetches a code for an id a code was sent for, whatever the switch did since`() {
        step("id-1", automatic = true)
        plan.codeSent("id-1")
        assertEquals(Step.ReportActivationId("id-1"), step("id-1", automatic = false, trigger = Trigger.SwitchChanged))
        plan.awaitingAnswer(Step.ActivateAutomatically("id-1"))

        for (trigger in Trigger.entries) {
            assertNull(trigger.name, step("id-1", automatic = true, trigger = trigger))
        }
    }

    @Test
    fun `a code sent while the switch is off stops the automatic step turned on after it`() {
        step("id-1", automatic = false)
        plan.codeSent("id-1")

        assertNull(step("id-1", automatic = true, trigger = Trigger.SwitchChanged))
    }

    @Test
    fun `a code sent for one id does not stop the automatic step for another`() {
        plan.codeSent("id-1")

        assertEquals(Step.ActivateAutomatically("id-2"), step("id-2", automatic = true))
    }

    @Test
    fun `a setup that answers a refusal for setup lets the automatic step run for the id again`() {
        step("id-1", automatic = false)
        plan.codeSent("id-1")
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
        plan.setupAnswered(setUp = true)

        assertEquals(
            Step.ActivateAutomatically("id-1"),
            step("id-1", automatic = true, trigger = Trigger.SwitchChanged),
        )
    }

    @Test
    fun `an activation or setup that asked for no setup keeps a sent code's id stopped`() {
        step("id-1", automatic = false)
        plan.codeSent("id-1")
        plan.setupAnswered(setUp = true)

        assertNull(step("id-1", automatic = true, trigger = Trigger.SwitchChanged))
    }

    @Test
    fun `a setup that answers a refusal for setup runs the automatic step again in the same mode`() {
        step("id-1", automatic = true)
        plan.codeSent("id-1")
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
        plan.setupAnswered(setUp = true)

        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true, trigger = Trigger.WorkEnded))
    }

    @Test
    fun `a step the token server answered is not run again by the next screen`() {
        val step = step("id-1", automatic = true)!!
        plan.awaitingAnswer(step)
        plan.answered(step)

        for (trigger in Trigger.entries) {
            assertNull("$trigger", step("id-1", automatic = true, trigger = trigger))
        }
    }

    @Test
    fun `an answer to another step leaves the step awaiting its answer`() {
        val step = step("id-1", automatic = true)!!
        plan.awaitingAnswer(step)
        plan.answered(Step.ReportActivationId("id-1"))

        assertEquals(step, step("id-1", automatic = true, trigger = Trigger.Appeared))
    }

    @Test
    fun `an activation that ends a refusal for setup without one keeps a sent code's id stopped`() {
        step("id-1", automatic = true)
        plan.codeSent("id-1")
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
        plan.setupAnswered(setUp = false)

        for (trigger in Trigger.entries) {
            assertNull("$trigger", step("id-1", automatic = true, trigger = trigger))
        }
        step("id-1", automatic = false)
        assertNull("after the switch went off and on", step("id-1", automatic = true, trigger = Trigger.SwitchChanged))
    }

    @Test
    fun `only the first claim on an id's automatic send is granted, and a typed code takes it`() {
        assertTrue(plan.claimCodeSend("id-1"))
        assertFalse(plan.claimCodeSend("id-1"))
        assertTrue(plan.claimCodeSend("id-2"))

        plan.codeSent("id-3")
        assertFalse(plan.claimCodeSend("id-3"))
    }

    @Test
    fun `an id's sent code is kept after a later id's, so the earlier id is not sent again`() {
        assertTrue(plan.claimCodeSend("id-1"))
        assertTrue(plan.claimCodeSend("id-2"))

        assertNull(step("id-1", automatic = true, trigger = Trigger.Appeared))
        assertFalse(plan.claimCodeSend("id-1"))
    }

    @Test
    fun `a refusal is shown for its own id only`() {
        plan.automaticCodeRefused("id-1", "✗ The code isn't right")

        assertEquals("✗ The code isn't right", plan.refusalFor("id-1")?.line)
        assertNull(plan.refusalFor("id-2"))
    }

    @Test
    fun `a refusal is retired by a code sent, a setup, or a dismissed sheet, and each tells the screens`() {
        val retirements =
            listOf<(PendingActivationPlan) -> Unit>(
                { it.codeSent("id-1") },
                { it.setupAnswered(setUp = true) },
                { it.refusalDismissed() },
            )
        for (retire in retirements) {
            val plan = PendingActivationPlan()
            plan.automaticCodeRefused("id-1", "✗ The code isn't right")
            val before = plan.changes.value

            retire(plan)

            assertNull(plan.refusalFor("id-1"))
            assertTrue("no change was signalled", plan.changes.value > before)
        }
    }

    @Test
    fun `an activation that ends without a setup keeps the refusal`() {
        plan.automaticCodeRefused("id-1", "✗ The code isn't right")

        plan.setupAnswered(setUp = false)

        assertEquals("✗ The code isn't right", plan.refusalFor("id-1")?.line)
    }

    @Test
    fun `a setup that answers a refusal for setup lifts only that id's sent mark`() {
        assertTrue(plan.claimCodeSend("id-1"))
        assertTrue(plan.claimCodeSend("id-2"))
        plan.setupAsked("id-2", reason = "✗ Set the terminal up again")

        plan.setupAnswered(setUp = true)

        assertFalse("the earlier id may be sent again", plan.claimCodeSend("id-1"))
        assertTrue(plan.claimCodeSend("id-2"))
    }

    @Test
    fun `a hold for setup asked and answered each tells the screens`() {
        val asked = plan.changes.value
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
        assertTrue(plan.changes.value > asked)

        val answered = plan.changes.value
        plan.setupAnswered(setUp = true)
        assertTrue(plan.changes.value > answered)
    }

    @Test
    fun `a setup that answers a hold and retires a refusal tells the screens once, after both`() =
        runTest {
            plan.automaticCodeRefused("id-1", "✗ The code isn't right")
            plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
            val seen = mutableListOf<Pair<Boolean, Boolean>>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                plan.changes.collect { seen += plan.holdsForSetup to (plan.refusalFor("id-1") != null) }
            }
            seen.clear()

            plan.setupAnswered(setUp = true)

            assertEquals("a screen read the plan halfway through the change", listOf(false to false), seen)
        }

    @Test
    fun `a code sent over a refusal tells the screens once`() {
        plan.automaticCodeRefused("id-1", "✗ The code isn't right")
        val before = plan.changes.value

        plan.codeSent("id-1")

        assertEquals(before + 1, plan.changes.value)
    }

    @Test
    fun `a hold asked once the session stopped waiting holds every screen and no id`() {
        plan.setupAsked(null, reason = "✗ Set the terminal up again")

        assertTrue(plan.holdsForSetup)
        assertEquals("✗ Set the terminal up again", plan.holdReason)

        plan.setupAnswered(setUp = true)

        assertFalse(plan.holdsForSetup)
        assertNull(plan.holdReason)
    }

    @Test
    fun `a session waiting again after a hold taken with no id answers it`() {
        plan.setupAsked(null, reason = "✗ Set the terminal up again")
        val before = plan.changes.value

        plan.sessionWaits("id-1")

        assertFalse(plan.holdsForSetup)
        assertEquals(before + 1, plan.changes.value)
        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true))
    }

    @Test
    fun `a session waiting under the held id keeps the hold, and under another id answers it`() {
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")

        plan.sessionWaits("id-1")
        assertTrue(plan.holdsForSetup)
        assertNull(step("id-1", automatic = true))

        plan.sessionWaits("id-2")
        assertFalse(plan.holdsForSetup)
        assertEquals(Step.ActivateAutomatically("id-2"), step("id-2", automatic = true))
    }

    @Test
    fun `a hold for setup is lifted by an activation that does not ask for one, as by a setup`() {
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")

        plan.setupAnswered(setUp = false)

        assertFalse(plan.holdsForSetup)
        assertFalse(plan.waitsForSetup("id-1"))
    }

    @Test
    fun `a failed setup stops showing the hold once the session stops waiting, and a new refusal shows it again`() {
        plan.setupAsked("id-1", reason = "✗ Set the terminal up again")
        val before = plan.changes.value

        plan.setupFailed()

        assertEquals(before + 1, plan.changes.value)
        assertTrue(plan.holdsForSetup)
        assertTrue("a session still waiting shows the hold", plan.showsHold("id-1"))
        assertFalse(plan.showsHold(null))

        plan.setupAsked(null, reason = "✗ Set the terminal up again")

        assertTrue(plan.showsHold(null))
    }

    @Test
    fun `a failed setup with nothing held changes nothing`() {
        val before = plan.changes.value

        plan.setupFailed()

        assertEquals(before, plan.changes.value)
        assertFalse(plan.showsHold(null))
    }

    @Test
    fun `a session waiting again under a sent id after a hold with no id runs the automatic step again`() {
        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true))
        assertTrue(plan.claimCodeSend("id-1"))
        plan.setupAsked(null, reason = "✗ Set the terminal up again")

        plan.sessionWaits("id-1")

        assertFalse(plan.holdsForSetup)
        assertEquals(Step.ActivateAutomatically("id-1"), step("id-1", automatic = true))
    }
}
