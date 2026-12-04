package com.payabli.sdk.payin.ui

import org.junit.Assert.assertFalse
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

    /** A form that took the free flow, drew it, and gave it back on a success. */
    private fun completedForm(): LeaseHold =
        LeaseHold(lease, stops = false).also {
            it.onRemembered()
            it.complete()
        }
}
