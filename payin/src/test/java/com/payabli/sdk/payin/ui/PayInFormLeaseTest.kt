package com.payabli.sdk.payin.ui

import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which form at a flow may drop what its method has no box for. */
class PayInFormLeaseTest {
    private val lease = PayInFormLease()

    @Test
    fun aCompletedFormAloneOnTheFlowDrops() {
        val form = completedForm()

        assertTrue(form.drops)
    }

    @Test
    fun twoCompletedFormsDrawingAFreeFlowDropNothing() {
        val first = completedForm()
        val second = completedForm()

        assertFalse("the first form would empty a field typed in the second", first.drops)
        assertFalse("the second form would empty a field typed in the first", second.drops)
    }

    @Test
    fun onlyTheFormHoldingTheFlowDropsBesideACompletedForm() {
        val completed = completedForm()
        val holding = LeaseHold(lease, stops = false).also { it.onRemembered() }

        assertTrue(holding.drops)
        assertFalse(completed.drops)
    }

    @Test
    fun aSuccessThenARetakeMovesTheRoleToCompletedAndBackToOpen() {
        val role = mutableStateOf(PayInFormSeatRole.Open)
        val form = LeaseHold(lease, stops = false, role).also { it.onRemembered() }

        form.complete()
        assertEquals(PayInFormSeatRole.Completed, role.value)
        assertTrue(form.takeToSubmit())
        assertEquals(PayInFormSeatRole.Open, role.value)
    }

    @Test
    fun aCompletedFormRestoredDrawsWithoutTakingTheFlow() {
        val restored = LeaseHold(lease, stops = false, mutableStateOf(PayInFormSeatRole.Completed))
        val holding = LeaseHold(lease, stops = false).also { it.onRemembered() }
        restored.onRemembered()

        assertTrue(restored.draws)
        assertTrue(holding.draws)
        assertSame(holding, lease.holder)
    }

    @Test
    fun aSkippedFormRestoredStaysSkippedOnAFreeFlow() {
        val role = mutableStateOf(PayInFormSeatRole.Skipped)
        val restored = LeaseHold(lease, stops = true, role).also { it.onRemembered() }

        assertFalse(restored.draws)
        assertFalse(restored.takeToSubmit())
        assertNull(lease.holder)
    }

    @Test
    fun aFormRefusedAtSubmitIsSkippedForGood() {
        val completed = completedForm()
        LeaseHold(lease, stops = false).also { it.onRemembered() }

        assertFalse(completed.takeToSubmit())
        assertFalse(completed.draws)
    }

    /** A form that took the free flow, drew it, and gave it back on a success. */
    private fun completedForm(): LeaseHold =
        LeaseHold(lease, stops = false).also {
            it.onRemembered()
            it.complete()
        }
}
