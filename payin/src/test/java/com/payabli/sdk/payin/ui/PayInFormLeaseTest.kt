package com.payabli.sdk.payin.ui

import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which form at a flow draws it, decided as each form appears. */
class PayInFormLeaseTest {
    private val lease = PayInFormLease()

    @Test
    fun theFirstFormDrawsAndTheSecondIsSkipped() {
        val first = appeared()
        val second = appeared()

        assertTrue(first.draws)
        assertFalse(second.draws)
    }

    @Test
    fun aSkippedFormStaysSkippedOnceTheFirstLeaves() {
        val first = appeared()
        val second = appeared()

        first.onForgotten()

        assertFalse(second.draws)
        assertNull(lease.holder)
    }

    @Test
    fun aSecondFormStopsADebuggableApp() {
        appeared()
        val second = LeaseHold(lease, stops = true)

        assertThrows(IllegalStateException::class.java) { second.onRemembered() }
    }

    @Test
    fun aFormRestoredSkippedTakesNothingFromAFreeFlow() {
        val restored = LeaseHold(lease, stops = true, skipped = mutableStateOf(true)).also { it.onRemembered() }
        val holding = appeared()

        assertFalse(restored.draws)
        assertSame(holding, lease.holder)
    }

    @Test
    fun aFormArrivingAsTheFirstLeavesInOneCompositionDraws() {
        val first = appeared()
        val next = LeaseHold(lease, stops = true)

        first.onForgotten()
        next.onRemembered()

        assertTrue(next.draws)
    }

    private fun appeared() = LeaseHold(lease, stops = false).also { it.onRemembered() }
}
